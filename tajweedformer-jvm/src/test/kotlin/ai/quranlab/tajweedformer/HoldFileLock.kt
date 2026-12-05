package ai.quranlab.tajweedformer

/** Another process for the tests: holds the file lock of `args[0]` (as a second app process would) until its input ends. */
object HoldFileLock {
    @JvmStatic
    fun main(args: Array<String>) {
        java.io.RandomAccessFile(args[0], "rw").use { f ->
            f.channel.lock().use {
                println("locked")
                System.out.flush()
                while (System.`in`.read() >= 0) {}
            }
        }
    }
}
