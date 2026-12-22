package com.termux.app;

import android.app.Activity;
import android.content.Context;

/** Public bridge from EGBox UI activity into package-private Termux internals. */
public final class EgboxTermuxHooks {
    private EgboxTermuxHooks() {}

    /** Installs the (pre-patched) Termux bootstrap if the prefix does not exist yet. */
    public static void installBootstrapIfNeeded(Activity activity, Runnable whenDone) {
        TermuxInstaller.setupBootstrapIfNeeded(activity, whenDone);
    }

    public static void setupStorageSymlinks(Context context) {
        TermuxInstaller.setupStorageSymlinks(context);
    }
}
