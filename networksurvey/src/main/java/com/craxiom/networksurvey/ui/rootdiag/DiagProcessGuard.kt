package com.craxiom.networksurvey.ui.rootdiag

/**
 * Runs under the root shell before a new collector is started.
 *
 * A killed or replaced app can leave the previous native collector holding a
 * vendor DIAG socket. Only a process whose working directory *and* executable
 * both belong to this app's private temporary directory is terminated. Other
 * DIAG service FDs are reported for diagnostics and are never killed.
 */
internal object DiagProcessGuard {
    const val LOG_PREFIX = "wireless-root-diag: process_guard "

    fun shellPrelude(): String = """
        collector_owned_by_app() {
            cwd=${'$'}(readlink "/proc/${'$'}1/cwd" 2>/dev/null) || return 1
            case "${'$'}cwd" in
                /data/local/tmp/wireless-root-diag.*) ;;
                *) return 1 ;;
            esac
            exe=${'$'}(readlink "/proc/${'$'}1/exe" 2>/dev/null) || return 1
            case "${'$'}exe" in
                /data/local/tmp/wireless-root-diag.*/collector*) return 0 ;;
                *) return 1 ;;
            esac
        }

        stale_found=0
        stale_terminated=0
        stale_forced=0
        stale_pids=
        for proc in /proc/[0-9]*; do
            pid=${'$'}{proc##*/}
            [ "${'$'}pid" = "${'$'}${'$'}" ] && continue
            name=
            IFS= read -r name < "${'$'}proc/comm" 2>/dev/null || continue
            [ "${'$'}name" = collector ] || continue
            collector_owned_by_app "${'$'}pid" || continue
            stale_found=${'$'}((stale_found + 1))
            if kill -TERM "${'$'}pid" 2>/dev/null; then
                stale_terminated=${'$'}((stale_terminated + 1))
                stale_pids="${'$'}stale_pids ${'$'}pid"
            fi
        done

        # Give libdiag time to release its vendor socket, then re-check identity
        # immediately before a forced kill so a reused PID can never be hit.
        tries=0
        while [ "${'$'}tries" -lt 5 ]; do
            live=0
            for pid in ${'$'}stale_pids; do
                collector_owned_by_app "${'$'}pid" && live=1
            done
            [ "${'$'}live" -eq 0 ] && break
            sleep 1
            tries=${'$'}((tries + 1))
        done
        for pid in ${'$'}stale_pids; do
            if collector_owned_by_app "${'$'}pid"; then
                kill -KILL "${'$'}pid" 2>/dev/null && stale_forced=${'$'}((stale_forced + 1))
            fi
        done

        # A full /proc/*/fd walk can take longer than the collector watchdog on
        # Samsung devices. Only DIAG-named services can be inspected safely here.
        diag_service_count=0
        diag_services=
        for proc in /proc/[0-9]*; do
            pid=${'$'}{proc##*/}
            [ "${'$'}pid" = "${'$'}${'$'}" ] && continue
            name=
            IFS= read -r name < "${'$'}proc/comm" 2>/dev/null || continue
            case "${'$'}name" in
                *diag*|*Diag*) ;;
                *) continue ;;
            esac
            held=
            for fd in "${'$'}proc"/fd/*; do
                target=${'$'}(readlink "${'$'}fd" 2>/dev/null) || continue
                case "${'$'}target" in
                    /dev/diag|/dev/diag/*|/dev/*diag*|/dev/*Diag*) held="${'$'}target" ;;
                    *) continue ;;
                esac
                entry="${'$'}pid:${'$'}name:${'$'}{held#/dev/}"
                if [ -z "${'$'}diag_services" ]; then diag_services="${'$'}entry"
                else diag_services="${'$'}diag_services,${'$'}entry"
                fi
                diag_service_count=${'$'}((diag_service_count + 1))
                break
            done
        done
        printf 'wireless-root-diag: process_guard stale=%s terminated=%s forced=%s diag_services=%s owners=[%s]\n' \
            "${'$'}stale_found" "${'$'}stale_terminated" "${'$'}stale_forced" \
            "${'$'}diag_service_count" "${'$'}diag_services"
    """.trimIndent()
}
