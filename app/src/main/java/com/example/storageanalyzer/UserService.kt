package com.example.storageanalyzer

// Runs inside Shizuku's process, as shell (adb) or root.
class UserService : IUserService.Stub() {
    override fun destroy() { System.exit(0) }

    override fun exec(cmd: String): String {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val sb = StringBuilder()
        val buf = ByteArray(4096)
        val ins = p.inputStream
        val end = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < end) {
            if (ins.available() > 0) {
                val n = ins.read(buf)
                if (n < 0) break
                sb.append(String(buf, 0, n))
                if (sb.length > 200_000) { sb.append("\n[output truncated]"); break }
            } else if (!p.isAlive) break
            else Thread.sleep(30)
        }
        p.destroy()
        return sb.toString()
    }
}
