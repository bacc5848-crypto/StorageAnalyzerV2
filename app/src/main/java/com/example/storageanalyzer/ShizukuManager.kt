package com.example.storageanalyzer

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import rikka.shizuku.Shizuku

class ShizukuManager(private val ctx: Context, private val onChange: () -> Unit) {
    enum class State { NOT_RUNNING, NO_PERMISSION, CONNECTING, READY }

    var state = State.NOT_RUNNING; private set
    var uid = -1; private set
    private var svc: IUserService? = null
    private var binding = false
    private val main = Handler(Looper.getMainLooper())

    private val args = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, UserService::class.java.name))
        .daemon(false).processNameSuffix("storage").version(1)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName, b: IBinder) {
            svc = IUserService.Stub.asInterface(b); binding = false
            uid = try { Shizuku.getUid() } catch (e: Throwable) { 2000 }
            state = State.READY; onChange()
        }
        override fun onServiceDisconnected(n: ComponentName) { svc = null; binding = false; refresh() }
    }
    private val binderRecv = Shizuku.OnBinderReceivedListener { refresh() }
    private val binderDead = Shizuku.OnBinderDeadListener { svc = null; binding = false; state = State.NOT_RUNNING; onChange() }
    private val permResult = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }

    fun start() {
        Shizuku.addBinderReceivedListenerSticky(binderRecv)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permResult)
        refresh()
    }

    fun stop() {
        Shizuku.removeBinderReceivedListener(binderRecv)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permResult)
        try { if (svc != null) Shizuku.unbindUserService(args, conn, true) } catch (e: Throwable) { }
    }

    fun refresh() {
        state = try {
            when {
                !Shizuku.pingBinder() -> State.NOT_RUNNING
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> State.NO_PERMISSION
                svc != null -> State.READY
                else -> { connect(); State.CONNECTING }
            }
        } catch (e: Throwable) { State.NOT_RUNNING }
        onChange()
    }

    private fun connect() {
        if (binding) return
        binding = true
        Shizuku.bindUserService(args, conn)
    }

    fun requestPermission() {
        if (Shizuku.shouldShowRequestPermissionRationale())
            Toast.makeText(ctx, "Permission was denied. Allow it inside the Shizuku app.", Toast.LENGTH_LONG).show()
        else Shizuku.requestPermission(100)
    }

    fun exec(cmd: String, cb: (String) -> Unit) {
        val s = svc ?: run { cb("Shizuku not connected"); return }
        Thread {
            val r = try { s.exec(cmd) } catch (e: Throwable) { "error: ${e.message}" }
            main.post { cb(r) }
        }.start()
    }
}
