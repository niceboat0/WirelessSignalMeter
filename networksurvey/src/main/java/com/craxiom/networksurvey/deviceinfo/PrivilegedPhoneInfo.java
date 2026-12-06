package com.craxiom.networksurvey.deviceinfo;

import android.annotation.SuppressLint;
import android.os.IBinder;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/**
 * Reads the phone and SIM identifiers that ordinary apps cannot read since
 * Android 10 (IMEI, MEID, IMSI, ICCID, MSISDN), for the device information page
 * (#98). It is not part of the app's UI process: the app starts it as root with
 *
 * <pre>CLASSPATH=&lt;apk&gt; app_process /system/bin com.craxiom.networksurvey.deviceinfo.PrivilegedPhoneInfo &lt;slot&gt;:&lt;subId&gt; ...</pre>
 *
 * and parses the {@code key=value} lines it prints. A slot without an active
 * subscription is passed with subId -1 so its IMEI is still read.
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"})
public final class PrivilegedPhoneInfo {
    /* Root may name any package (AppOps skips the package check for uid 0); the
       shell package holds READ_PRIVILEGED_PHONE_STATE on every release. */
    private static final String CALLING_PACKAGE = "com.android.shell";

    private PrivilegedPhoneInfo() {
    }

    public static void main(String[] args) {
        System.out.println("uid=" + android.os.Process.myUid());
        Object phone = service("phone", "com.android.internal.telephony.ITelephony");
        Object subInfo = service("iphonesubinfo", "com.android.internal.telephony.IPhoneSubInfo");
        for (String arg : args) {
            int colon = arg.indexOf(':');
            if (colon <= 0) continue;
            int slot;
            int subId;
            try {
                slot = Integer.parseInt(arg.substring(0, colon));
                subId = Integer.parseInt(arg.substring(colon + 1));
            } catch (NumberFormatException ignored) {
                continue;
            }
            String prefix = "sim." + slot + ".";
            print(prefix + "imei", first(
                    call(phone, "getImeiForSlot", slot),
                    call(subInfo, "getDeviceIdForPhone", slot)));
            print(prefix + "meid", call(phone, "getMeidForSlot", slot));
            if (subId < 0) continue;
            print(prefix + "imeisv", call(subInfo, "getDeviceSvnUsingSubId", subId));
            print(prefix + "imsi", call(subInfo, "getSubscriberIdForSubscriber", subId));
            print(prefix + "iccid", call(subInfo, "getIccSerialNumberForSubscriber", subId));
            print(prefix + "msisdn", first(
                    call(subInfo, "getLine1NumberForSubscriber", subId),
                    call(subInfo, "getMsisdnForSubscriber", subId)));
        }
        System.out.flush();
    }

    private static Object service(String name, String iface) {
        try {
            Class<?> manager = Class.forName("android.os.ServiceManager");
            Object binder = manager.getMethod("getService", String.class).invoke(null, name);
            if (binder == null) {
                System.out.println("error.service." + name + "=missing");
                return null;
            }
            Class<?> stub = Class.forName(iface + "$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
        } catch (Throwable error) {
            System.out.println("error.service." + name + "=" + describe(error));
            return null;
        }
    }

    /**
     * Hidden AIDL signatures change between releases (Android 11 added a
     * callingFeatureId). Every overload with one int parameter and String
     * parameters is tried: the int gets the id, the first String the calling
     * package and any further String null.
     */
    private static String call(Object target, String method, int id) {
        if (target == null) return null;
        for (Method candidate : target.getClass().getMethods()) {
            if (!candidate.getName().equals(method)) continue;
            Class<?>[] types = candidate.getParameterTypes();
            Object[] values = new Object[types.length];
            boolean idPlaced = false;
            boolean packagePlaced = false;
            boolean usable = true;
            for (int i = 0; i < types.length; i++) {
                if (types[i] == int.class && !idPlaced) {
                    values[i] = id;
                    idPlaced = true;
                } else if (types[i] == String.class) {
                    values[i] = packagePlaced ? null : CALLING_PACKAGE;
                    packagePlaced = true;
                } else {
                    usable = false;
                    break;
                }
            }
            if (!usable || !idPlaced) continue;
            try {
                Object result = candidate.invoke(target, values);
                if (result != null && !result.toString().isEmpty()) return result.toString();
            } catch (Throwable error) {
                System.out.println("error." + method + "=" + describe(error));
            }
        }
        return null;
    }

    private static String first(String a, String b) {
        return a != null ? a : b;
    }

    private static void print(String key, String value) {
        if (value == null) return;
        String clean = value.replace('\n', ' ').replace('\r', ' ').trim();
        if (!clean.isEmpty()) System.out.println(key + "=" + clean);
    }

    private static String describe(Throwable error) {
        Throwable cause = error instanceof InvocationTargetException && error.getCause() != null
                ? error.getCause() : error;
        String message = cause.getMessage();
        String text = cause.getClass().getSimpleName() + (message == null ? "" : ": " + message);
        return text.replace('\n', ' ').replace('\r', ' ');
    }
}
