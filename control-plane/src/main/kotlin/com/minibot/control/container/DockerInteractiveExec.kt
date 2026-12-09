package com.minibot.control.container

import com.github.dockerjava.api.DockerClient
import com.github.dockerjava.api.async.ResultCallback
import com.github.dockerjava.api.model.Frame
import java.io.PipedInputStream
import java.io.PipedOutputStream

/** 一个持续存在的容器内交互进程，stdin 可继续写入。 */
interface InteractiveExec : AutoCloseable {
    fun write(bytes: ByteArray)
    fun write(text: String) = write(text.toByteArray(Charsets.UTF_8))
}

internal fun DockerClient.openInteractiveExec(
    containerId: String,
    cwd: String?,
    onOutput: (stream: String, chunk: ByteArray) -> Unit,
    user: String? = null,
): InteractiveExec {
    val exec = execCreateCmd(containerId)
        .withAttachStdin(true)
        .withAttachStdout(true)
        .withAttachStderr(true)
        .withCmd("sh")
        .also { cwd?.let { dir -> it.withWorkingDir(dir) } }
        .also {
            user?.takeIf { spec -> spec.isNotBlank() }?.let { spec ->
                it.withUser(spec).withEnv(listOf("HOME=" + (cwd?.takeIf { it.isNotBlank() } ?: "/workspace"), "USER=minibot-workspace"))
            }
        }
        .exec()
    val input = PipedInputStream(64 * 1024)
    val writer = PipedOutputStream(input)
    val callback = object : ResultCallback.Adapter<Frame>() {
        override fun onNext(frame: Frame) {
            val stream = if (frame.streamType == com.github.dockerjava.api.model.StreamType.STDERR) "stderr" else "stdout"
            onOutput(stream, frame.payload ?: ByteArray(0))
        }
    }
    execStartCmd(exec.id)
        .withDetach(false)
        .withTty(false)
        .withStdIn(input)
        .exec(callback)
    return object : InteractiveExec {
        override fun write(bytes: ByteArray) {
            writer.write(bytes)
            writer.flush()
        }

        override fun close() {
            runCatching { writer.close() }
            runCatching { input.close() }
            runCatching { callback.close() }
        }
    }
}
