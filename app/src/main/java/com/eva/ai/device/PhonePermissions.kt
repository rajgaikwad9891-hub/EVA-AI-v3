package com.eva.ai.device

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow

/**
 * Runtime-permission helper for answering / rejecting incoming calls.
 *
 * DeviceActions has no Activity, so it asks for permissions by emitting on [requests]; MainActivity collects
 * that flow and shows the system dialog (see EvaRoot). If the app is not on screen nothing is shown and the
 * spoken/written reply tells the user to grant the permission.
 */
object PhonePermissions {
    val ANSWER = Manifest.permission.ANSWER_PHONE_CALLS
    val STATE = Manifest.permission.READ_PHONE_STATE
    val CONTACTS = Manifest.permission.READ_CONTACTS
    val ALL: Array<String> = arrayOf(ANSWER, STATE)

    /** Permissions the UI layer should request next. */
    val requests = MutableSharedFlow<Array<String>>(extraBufferCapacity = 1)

    private fun has(ctx: Context, p: String) =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    fun hasAnswer(ctx: Context) = has(ctx, ANSWER)
    fun hasReadState(ctx: Context) = has(ctx, STATE)
    fun hasContacts(ctx: Context) = has(ctx, CONTACTS)
    fun requestContacts(ctx: Context): Boolean = !hasContacts(ctx) && requests.tryEmit(arrayOf(CONTACTS))
    fun missing(ctx: Context): Array<String> = ALL.filterNot { has(ctx, it) }.toTypedArray()

    /** Asks the UI to request whatever is missing. Returns true if a request was emitted. */
    fun requestMissing(ctx: Context): Boolean {
        val m = missing(ctx)
        return m.isNotEmpty() && requests.tryEmit(m)
    }
}
