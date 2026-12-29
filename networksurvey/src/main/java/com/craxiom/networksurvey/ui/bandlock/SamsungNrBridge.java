package com.craxiom.networksurvey.ui.bandlock;

import android.os.IBinder;
import android.telephony.SubscriptionManager;
import java.lang.reflect.Method;

/** Root app_process entry point. A legacy global setter may only target the data SIM. */
public final class SamsungNrBridge {
    public static void main(String[] args) {
        try {
            int slot = Integer.parseInt(args[0]);
            int sub = Integer.parseInt(args[1]);
            int mode = Integer.parseInt(args[2]);
            if (slot < 0 || slot > 1 || sub < 0 || mode < -1 || mode > 2 ||
                    SubscriptionManager.getSlotIndex(sub) != slot) return;
            Object binder = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "isemtelephony");
            Class<?> api = Class.forName("com.android.internal.telephony.ISemTelephony");
            Object service = Class.forName(api.getName() + "$Stub")
                    .getMethod("asInterface", IBinder.class).invoke(null, binder);
            Method get, set;
            Object[] read, write;
            try {
                get = api.getMethod("getNrMode", int.class);
                set = api.getMethod("setNrMode", int.class, int.class, boolean.class, String.class);
                read = new Object[]{slot};
                write = new Object[]{slot, mode, false, "root"};
            } catch (NoSuchMethodException legacy) {
                if (SubscriptionManager.getDefaultDataSubscriptionId() != sub) return;
                get = api.getMethod("getNrMode");
                set = api.getMethod("setNrMode", int.class);
                read = new Object[0];
                write = new Object[]{mode};
            }
            int before = (Integer) get.invoke(service, read);
            if (before < 0 || before > 2) return;
            if (mode >= 0 && before != mode && !Boolean.TRUE.equals(set.invoke(service, write))) return;
            System.out.println("SEM_NR=" + get.invoke(service, read));
        } catch (Exception e) {
            System.out.println("SEM_ERROR=" + e.getClass().getSimpleName());
        }
    }
}
