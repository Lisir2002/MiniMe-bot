package com.minibot.control.container

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.core.command.ExecStartResultCallback
import java.io.Closeable
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream

/**
 * 附着在容器里的长期进程（插件运行时用）。
 *
 * stdin/stdout 都是活的管道：只要控制面不关闭 stdin，插件进程就能持续收到 NDJSON 请求；
 * 关闭 stdin 等于告诉插件"宿主退出了"，SDK 会自行收尾退出，不需要额外发信号。
 */
interface StdioProcess : Closeable {
    /** 写入插件进程 stdin 的管道；每次写完必须 flush。 */
    val stdin: OutputStream

    /** 进程是否仍在运行；stdout 结束时为 false。 */
    val isRunning: Boolean

    /** 关闭 stdin 与输出流，容器内进程随之退出。 */
    fun stop()
}

internal fun DockerClient.openStdioProcess(
    containerId: String,
    command: List<String>,
    environment: Map<String, String>,
    cwd: String?,
    user: String?,
    onStdout: (ByteArray) -> Unit,
    onStderr: (ByteArray) -> Unit,
): StdioProcess {
    require(command.isNotEmpty()) { "command must not be empty" }
    val stdinWriter = PipedOutputStream()
    val stdinReader = PipedInputStream(stdinWriter, STDIN_BUFFER_BYTES)

    val create = execCreateCmd(containerId)
        .withAttachStdin(true)
        .withAttachStdout(true)
        .withAttachStderr(true)
        .withCmd(*command.toTypedArray())
    if (environment.isNotEmpty()) {
        create.withEnv(environment.map { (key, value) -> "$key=$value" })
    }
    cwd?.takeIf { it.isNotBlank() }?.let { create.withWorkingDir(it) }
    user?.takeIf { it.isNotBlank() }?.let { create.withUser(it) }
    val execId = create.exec().id

    val state = CallbackState()
    val stdoutSink = ChunkSink(onStdout)
    val stderrSink = ChunkSink(onStderr)
    val callback = object : ExecStartResultCallback(stdoutSink, stderrSink) {
        override fun onComplete() {
            state.finished = true
            super.onComplete()
        }

        override fun onError(throwable: Throwable) {
            state.finished = true
            super.onError(throwable)
        }
    }
    // stdin 由 docker 侧异步泵入：控制面写入多少就转给容器里的进程多少。
    execStartCmd(execId).withDetach(false).withTty(false).withStdIn(stdinReader).exec(callback)
    return DockerStdioProcess(execId, stdinWriter, callback, state)
}

private class CallbackState {
    @Volatile
    var finished = false
}

/** 把 docker 回调送来的字节块转交给调用方。 */
private class ChunkSink(callback: (ByteArray) -> Unit) : OutputStream() {
    private val forward: (ByteArray) -> Unit = callback

    override fun write(b: Int) {
        forward(byteArrayOf(b.toByte()))
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (len <= 0) return
        val slice = if (off == 0 && len == b.size) b else b.copyOfRange(off, off + len)
        forward(slice)
    }
}

private class DockerStdioProcess(
    private val execId: String,
    override val stdin: OutputStream,
    private val callback: ExecStartResultCallback,
    private val state: CallbackState,
) : StdioProcess {

    @Volatile
    private var stopped = false

    override val isRunning: Boolean
        get() = !stopped && !state.finished

    override fun stop() {
        if (stopped) return
        stopped = true
        runCatching { stdin.close() }
        runCatching { callback.close() }
    }

    override fun close() = stop()

    override fun toString(): String = "DockerStdioProcess(exec=$execId)"
}

private const val STDIN_BUFFER_BYTES = 256 * 1024