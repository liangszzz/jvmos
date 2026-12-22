package jkern.kernel;

import jkern.api.Store;

/** The system store and the policy that guards it. Public so jkern.api can reach it; the package is not exported. */
public final class StoreHolder {
    static volatile Store store;
    static volatile boolean allowed = true;

    public static Store get() {
        if (!allowed) throw new SecurityException("the application was not granted the data store (jkern.main.store=off)");
        Store s = store;
        if (s == null) throw new IllegalStateException("no data disk is attached to this system");
        return s;
    }

    private StoreHolder() {}
}
