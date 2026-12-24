package com.instanthotspot.adb

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.instanthotspot.protocol.HelperProtocol

/**
 * Receives the detached shell-level helper's Binder (same pattern as Shizuku).
 * Rejects every caller except UID 2000 (com.android.shell).
 */
class HelperBinderProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callingUid = Binder.getCallingUid()
        if (callingUid != HelperProtocol.SHELL_UID) {
            throw SecurityException("Rejected non-shell caller UID: $callingUid")
        }
        if (method != HelperProtocol.PROVIDER_METHOD_SEND_BINDER) {
            throw IllegalArgumentException("Unsupported method: $method")
        }
        val binder = extras?.getBinder(HelperProtocol.EXTRA_BINDER)
            ?: throw IllegalArgumentException("Missing helper binder")
        if (binder.interfaceDescriptor != HelperProtocol.BINDER_DESCRIPTOR) {
            throw SecurityException("Unexpected binder descriptor: ${binder.interfaceDescriptor}")
        }
        HelperBinderHolder.setBinder(binder)
        return Bundle()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
