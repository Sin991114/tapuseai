package com.tapuseai.stealth

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * Manifest-declared ContentProvider receiving the live [IVirtualDisplayService] IBinder
 * directly from [ShellServiceMain] (`uid=2000`).
 *
 * Protected by:
 * 1. `android:permission="android.permission.INTERACT_ACROSS_USERS_FULL"` in AndroidManifest.xml
 * 2. Kernel `Binder.getCallingUid() == Process.SHELL_UID` (`2000`) enforcement
 * 3. Constant-time 256-bit `authToken` validation against pending/persisted session secrets
 */
class StealthBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (callingUid != Process.SHELL_UID) {
            throw SecurityException("StealthBinderProvider rejected caller uid=$callingUid")
        }
        if (method != METHOD_REGISTER_BINDER) {
            throw SecurityException("Unsupported StealthBinderProvider method: $method")
        }
        val payload = extras ?: throw IllegalArgumentException("Missing extras bundle")

        val ctx = context
        if (ctx != null) {
            ShellServiceBridge.ensureInitialized(ctx, triggerAutoRebind = false)
        }

        val authToken = payload.getString(EXTRA_AUTH_TOKEN)
        if (!ShellServiceBridge.verifyAuthToken(authToken)) {
            throw SecurityException("Invalid or expired StealthBinderProvider authToken")
        }

        val binder = payload.getBinder(EXTRA_BINDER)
            ?: throw IllegalArgumentException("Missing IBinder in registerBinder bundle")
        val versionCode = payload.getInt(EXTRA_VERSION_CODE, -1)
        val pid = payload.getInt(EXTRA_PID, -1)
        val rebindPort = payload.getInt(EXTRA_REBIND_PORT, -1)

        ShellServiceBridge.onBinderRegistered(
            context = ctx,
            binder = binder,
            versionCode = versionCode,
            pid = pid,
            rebindPort = rebindPort,
            authToken = authToken!!
        )

        return Bundle().apply { putBoolean("ok", true) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        throw SecurityException("query() is not supported on StealthBinderProvider")
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw SecurityException("insert() is not supported on StealthBinderProvider")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw SecurityException("delete() is not supported on StealthBinderProvider")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        throw SecurityException("update() is not supported on StealthBinderProvider")
    }

    companion object {
        const val METHOD_REGISTER_BINDER = "registerBinder"
        const val EXTRA_BINDER = "binder"
        const val EXTRA_AUTH_TOKEN = "authToken"
        const val EXTRA_VERSION_CODE = "versionCode"
        const val EXTRA_PID = "pid"
        const val EXTRA_REBIND_PORT = "rebindPort"
    }
}
