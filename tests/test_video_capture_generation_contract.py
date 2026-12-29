from pathlib import Path


VIDEO_ENCODER = Path(
    "android/app/src/main/java/dev/openstream/app/encoder/MediaCodecVideoEncoder.kt"
)
SRT_CLIENT = Path(
    "android/app/src/main/java/dev/openstream/app/stream/SrtStreamClient.kt"
)


def _block_after(source: str, marker: str) -> str:
    start = source.index(marker)
    brace = source.index("{", start)
    depth = 0
    for index in range(brace, len(source)):
        if source[index] == "{":
            depth += 1
        elif source[index] == "}":
            depth -= 1
            if depth == 0:
                return source[brace + 1 : index]
    raise AssertionError(f"Unclosed block after {marker!r}")


def test_video_callbacks_are_generation_bound_across_restart():
    source = VIDEO_ENCODER.read_text(encoding="utf-8")

    start = source[source.index("fun start(repeatPreviousFrameAfterUs: Long? = null)") : source.index("fun stop()")]
    stop = source[source.index("fun stop()") : source.index("private fun stopCallbackThread")]
    delivery = source[
        source.index("private fun deliverIfCurrent") : source.index("private fun chooseEncoder")
    ]

    assert "private val lifecycleLock = Any()" in source
    assert "private val deliveryLock = Any()" in source
    assert "private val callbackLock = Any()" in source
    assert "fun start(repeatPreviousFrameAfterUs: Long? = null) = synchronized(lifecycleLock)" in start
    assert "fun stop() = synchronized(lifecycleLock)" in stop

    start_delivery = _block_after(start, "synchronized(deliveryLock)")
    stop_delivery = _block_after(stop, "synchronized(deliveryLock)")
    callback_delivery = _block_after(delivery, "synchronized(deliveryLock)")

    assert "streamGeneration = nextGeneration" in start_delivery
    assert "streamGeneration += 1" in stop_delivery
    assert "if (streamGeneration != generation) return false" in callback_delivery
    assert "onEncodedAccessUnit(accessUnit)" in callback_delivery

    # Output buffers are copied/released while stop() is excluded from releasing
    # the MediaCodec instance, and payload delivery is revalidated afterwards.
    output_callback = source[
        source.index("override fun onOutputBufferAvailable") : source.index("override fun onError")
    ]
    callback_critical = _block_after(output_callback, "synchronized(callbackLock)")
    assert "if (streamGeneration != generation)" in callback_critical
    assert "deliverIfCurrent(generation, accessUnit)" in output_callback

    stop_callback = _block_after(stop, "synchronized(callbackLock)")
    assert "encoder.stop()" in stop_callback
    assert "encoder.release()" in stop_callback

    format_callback = source[
        source.index("override fun onOutputFormatChanged") : source.index("}, handler)")
    ]
    assert "if (streamGeneration != generation) return" in format_callback
    assert "deliverIfCurrent(" in format_callback


def test_video_encoder_callback_thread_is_reaped_on_stop_and_failed_start():
    source = VIDEO_ENCODER.read_text(encoding="utf-8")
    start = source[source.index("fun start(repeatPreviousFrameAfterUs: Long? = null)") : source.index("fun stop()")]
    stop = source[source.index("fun stop()") : source.index("private fun stopCallbackThread")]
    cleanup = source[
        source.index("private fun stopCallbackThread") : source.index("private fun deliverIfCurrent")
    ]

    assert "private var callbackThread: HandlerThread? = null" in source
    thread_setup = start[start.index('val thread = HandlerThread("OpenStreamEncoder")') :]
    assert 'HandlerThread("OpenStreamEncoder").apply { start() }' in thread_setup
    assert "callbackThread = thread" in thread_setup
    assert "val handler = Handler(thread.looper)" in thread_setup

    # Failed MediaCodec callback/start setup must not strand the just-created
    # HandlerThread, and normal stop must reap it even if codec is already null.
    failed_start = thread_setup[thread_setup.index("} catch (error: Throwable) {") :]
    assert "stopCallbackThread()" in failed_start
    assert failed_start.index("stopCallbackThread()") < failed_start.index("throw error")
    assert "val encoder = codec" in stop
    encoder_cleanup = _block_after(stop, "if (encoder != null)")
    assert "stopCallbackThread()" not in encoder_cleanup
    assert stop.index("stopCallbackThread()") > stop.index("if (encoder != null)")

    assert "callbackThread = null" in cleanup
    assert "thread.quitSafely()" in cleanup
    assert "thread.join(CALLBACK_THREAD_JOIN_TIMEOUT_MS)" in cleanup
    assert "if (thread.isAlive)" in cleanup
    assert "thread.quit()" in cleanup


def test_video_encoder_error_forces_generation_bound_session_recovery():
    encoder = VIDEO_ENCODER.read_text(encoding="utf-8")
    client = SRT_CLIENT.read_text(encoding="utf-8")

    error_callback = encoder[
        encoder.index("override fun onError") : encoder.index("override fun onOutputFormatChanged")
    ]
    assert "if (streamGeneration != generation) return" in error_callback
    assert "encoderFailure = true" in error_callback
    assert "deliverIfCurrent(" in error_callback

    send_video = client[
        client.index("fun sendVideoAccessUnit") : client.index("fun sendAudioAccessUnit")
    ]
    failure_guard = send_video.index("if (accessUnit.encoderFailure)")
    native_send = send_video.index("SrtNativeBridge.sendVideo")
    assert failure_guard < native_send
    failure_result = send_video[failure_guard:native_send]
    assert "markSendFailure(generation)" in failure_result
    assert "SrtSendResult(false, generation, recoveryRequired = true)" in failure_result
