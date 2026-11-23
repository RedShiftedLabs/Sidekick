package com.genymobile.scrcpy.companion.webrtc

import android.content.Context
import android.util.Log
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

enum class WebRtcBridgeState {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    ERROR
}

data class WebRtcCandidate(
        val sdpMid: String,
        val sdpMLineIndex: Int,
        val sdp: String,
)

/**
 * Embedded WebRTC DataChannel server for Android companion app.
 *
 * Traverses NAT and AP-isolated Wi-Fi (such as campus networks) via STUN
 * (stun:stun.l.google.com:19302). Bridges incoming WebRTC DataChannels directly to loopback TCP
 * (127.0.0.1:27183) where scrcpy TlsGate daemon listens, preserving 100% of pinned mTLS 1.3
 * security.
 */
class WebRtcBridgeServer(
        private val context: Context,
        private val scope: CoroutineScope,
        private val targetPortProvider: () -> Int = { 27183 },
        private val onLocalCandidate: (WebRtcCandidate) -> Unit = {},
        private val onAnswerGenerated: (String) -> Unit = {},
) {
    companion object {
        private const val TAG = "WebRtcBridgeServer"
        const val DEFAULT_STUN_SERVER = "stun:stun.l.google.com:19302"
        private val factoryInitialized = AtomicBoolean(false)

        fun ensureFactoryInitialized(context: Context) {
            if (factoryInitialized.compareAndSet(false, true)) {
                val options =
                        PeerConnectionFactory.InitializationOptions.builder(
                                        context.applicationContext
                                )
                                .setEnableInternalTracer(false)
                                .createInitializationOptions()
                PeerConnectionFactory.initialize(options)
                Log.i(TAG, "PeerConnectionFactory globally initialized")
            }
        }
    }

    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null

    private val _bridgeState = MutableStateFlow(WebRtcBridgeState.IDLE)
    val bridgeState: StateFlow<WebRtcBridgeState> = _bridgeState.asStateFlow()

    private val activeBridges = ConcurrentHashMap<String, Job>()
    private val pendingCandidates = mutableListOf<IceCandidate>()

    init {
        ensureFactoryInitialized(context)
    }

    @Synchronized
    fun start(): Boolean {
        if (peerConnection != null) {
            return true
        }

        try {
            val f = PeerConnectionFactory.builder().createPeerConnectionFactory()
            this.factory = f

            val iceServers =
                    listOf(PeerConnection.IceServer.builder(DEFAULT_STUN_SERVER).createIceServer())
            val rtcConfig =
                    PeerConnection.RTCConfiguration(iceServers).apply {
                        sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                        continualGatheringPolicy =
                                PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                    }

            val pc = f.createPeerConnection(rtcConfig, peerConnectionObserver)
            if (pc == null) {
                Log.e(TAG, "Failed to create WebRTC PeerConnection")
                _bridgeState.value = WebRtcBridgeState.ERROR
                return false
            }

            this.peerConnection = pc
            _bridgeState.value = WebRtcBridgeState.IDLE
            Log.i(TAG, "WebRtcBridgeServer started with STUN: $DEFAULT_STUN_SERVER")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error starting WebRtcBridgeServer: ${e.message}", e)
            _bridgeState.value = WebRtcBridgeState.ERROR
            return false
        }
    }

    @Synchronized
    fun stop() {
        activeBridges.values.forEach { it.cancel() }
        activeBridges.clear()
        pendingCandidates.clear()

        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null

        runCatching { factory?.dispose() }
        factory = null

        _bridgeState.value = WebRtcBridgeState.DISCONNECTED
        Log.i(TAG, "WebRtcBridgeServer stopped")
    }

    /** Process an incoming SDP offer received via BLE GATT or CloudSync signaling. */
    fun handleOffer(offerSdp: String) {
        if (peerConnection == null) {
            if (!start()) {
                Log.e(TAG, "Cannot handle offer: PeerConnection failed to initialize")
                return
            }
        }
        val pc = peerConnection ?: return
        _bridgeState.value = WebRtcBridgeState.CONNECTING

        val description = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        pc.setRemoteDescription(
                object : SdpObserver {
                    override fun onSetSuccess() {
                        Log.d(TAG, "Remote SDP offer set successfully, creating answer...")
                        drainPendingCandidates(pc)

                        val constraints =
                                MediaConstraints().apply {
                                    mandatory.add(
                                            MediaConstraints.KeyValuePair(
                                                    "OfferToReceiveVideo",
                                                    "false"
                                             )
                                    )
                                    mandatory.add(
                                            MediaConstraints.KeyValuePair(
                                                    "OfferToReceiveAudio",
                                                    "false"
                                            )
                                    )
                                }
                        pc.createAnswer(
                                object : SdpObserver {
                                    override fun onCreateSuccess(answer: SessionDescription?) {
                                        if (answer == null) return
                                        pc.setLocalDescription(
                                                object : SdpObserver {
                                                    override fun onSetSuccess() {
                                                        Log.i(
                                                                TAG,
                                                                "Local SDP answer set; dispatching to peer"
                                                        )
                                                        onAnswerGenerated(answer.description)
                                                    }
                                                    override fun onSetFailure(error: String?) {
                                                        Log.e(
                                                                TAG,
                                                                "Failed to set local answer: $error"
                                                        )
                                                        _bridgeState.value = WebRtcBridgeState.ERROR
                                                    }
                                                    override fun onCreateSuccess(
                                                            p0: SessionDescription?
                                                    ) {}
                                                    override fun onCreateFailure(p0: String?) {}
                                                },
                                                answer
                                        )
                                    }

                                    override fun onCreateFailure(error: String?) {
                                        Log.e(TAG, "Failed to create SDP answer: $error")
                                        _bridgeState.value = WebRtcBridgeState.ERROR
                                    }

                                    override fun onSetSuccess() {}
                                    override fun onSetFailure(p0: String?) {}
                                },
                                constraints
                        )
                    }

                    override fun onSetFailure(error: String?) {
                        Log.e(TAG, "Failed to set remote SDP offer: $error")
                        _bridgeState.value = WebRtcBridgeState.ERROR
                    }

                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onCreateFailure(p0: String?) {}
                },
                description
        )
    }

    /** Feed a remote ICE candidate discovered by the macOS peer. */
    @Synchronized
    fun addRemoteCandidate(candidate: WebRtcCandidate) {
        val iceCandidate = IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.sdp)
        val pc = peerConnection
        if (pc != null && pc.remoteDescription != null) {
            pc.addIceCandidate(iceCandidate)
            Log.d(TAG, "Added remote ICE candidate: ${candidate.sdpMid}")
        } else {
            pendingCandidates.add(iceCandidate)
            Log.d(TAG, "Queued remote ICE candidate (remote description not ready)")
        }
    }

    @Synchronized
    private fun drainPendingCandidates(pc: PeerConnection) {
        for (cand in pendingCandidates) {
            pc.addIceCandidate(cand)
        }
        pendingCandidates.clear()
    }

    private val peerConnectionObserver =
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) {
                    Log.d(TAG, "WebRTC Signaling state: $state")
                }

                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    Log.i(TAG, "WebRTC ICE connection state: $state")
                    when (state) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            _bridgeState.value = WebRtcBridgeState.CONNECTED
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            _bridgeState.value = WebRtcBridgeState.DISCONNECTED
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            _bridgeState.value = WebRtcBridgeState.ERROR
                        }
                        else -> {}
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}

                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    Log.d(TAG, "WebRTC ICE Gathering state: $state")
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        val fullAnswer = peerConnection?.localDescription?.description
                        if (!fullAnswer.isNullOrEmpty()) {
                            Log.i(TAG, "ICE gathering complete; updating published answer with embedded candidates")
                            onAnswerGenerated(fullAnswer)
                        }
                    }
                }

                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null) return
                    val webRtcCand =
                            WebRtcCandidate(
                                    sdpMid = candidate.sdpMid ?: "",
                                    sdpMLineIndex = candidate.sdpMLineIndex,
                                    sdp = candidate.sdp ?: "",
                            )
                    Log.d(
                            TAG,
                            "Discovered local ICE candidate: ${candidate.sdpMid} -> ${candidate.sdp}"
                    )
                    onLocalCandidate(webRtcCand)
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

                override fun onAddStream(stream: MediaStream?) {}

                override fun onRemoveStream(stream: MediaStream?) {}

                override fun onDataChannel(dataChannel: DataChannel?) {
                    if (dataChannel == null) return
                    Log.i(TAG, "Received incoming WebRTC DataChannel: '${dataChannel.label()}'")
                    setupDataChannelBridge(dataChannel)
                }

                override fun onRenegotiationNeeded() {
                    Log.d(TAG, "WebRTC Renegotiation needed")
                }

                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
            }

    /**
     * Transparently bridges an incoming WebRTC DataChannel to local TCP 127.0.0.1:targetPort
     * (TlsGate).
     */
    private fun setupDataChannelBridge(dataChannel: DataChannel) {
        val channelLabel = dataChannel.label()
        if (channelLabel == "probe") {
            Log.d(TAG, "Ignoring WebRTC probe channel")
            return
        }
        val targetPort = targetPortProvider()

        val earlyQueue = ConcurrentLinkedQueue<ByteArray>()
        val isStarted = AtomicBoolean(false)

        val observer =
                object : DataChannel.Observer {
                    @Volatile private var tcpSocket: Socket? = null
                    @Volatile private var tcpOut: OutputStream? = null

                    fun startBridge() {
                        if (!isStarted.compareAndSet(false, true)) return
                        val job =
                                scope.launch(Dispatchers.IO) {
                                    try {
                                        Log.i(
                                                TAG,
                                                "Connecting loopback TCP socket to 127.0.0.1:$targetPort for channel '$channelLabel'"
                                        )
                                        val socket =
                                                Socket("127.0.0.1", targetPort).apply {
                                                    tcpNoDelay = true
                                                    sendBufferSize = 512 * 1024
                                                    receiveBufferSize = 512 * 1024
                                                }
                                        tcpSocket = socket
                                        val out = socket.getOutputStream()
                                        tcpOut = out

                                        // Drain early messages received before TCP socket was connected
                                        while (true) {
                                            val early = earlyQueue.poll() ?: break
                                            out.write(early)
                                        }
                                        out.flush()

                                        val input = socket.getInputStream()
                                        val buffer = ByteArray(16384)

                                        while (isActive &&
                                                !socket.isClosed &&
                                                dataChannel.state() == DataChannel.State.OPEN) {
                                            val bytesRead = input.read(buffer)
                                            if (bytesRead == -1) {
                                                break
                                            }
                                            val chunk = ByteBuffer.wrap(buffer, 0, bytesRead)
                                            val sent =
                                                    dataChannel.send(
                                                            DataChannel.Buffer(chunk, true)
                                                    )
                                            if (!sent) {
                                                Log.w(
                                                        TAG,
                                                        "DataChannel buffer full or send failed on '$channelLabel'"
                                                )
                                            }
                                            while (dataChannel.bufferedAmount() > 1024 * 1024 &&
                                                    isActive) {
                                                delay(5)
                                            }
                                        }
                                    } catch (e: Exception) {
                                        Log.w(
                                                TAG,
                                                "Bridge loop ended for '$channelLabel': ${e.message}"
                                        )
                                    } finally {
                                        runCatching { tcpSocket?.close() }
                                        tcpSocket = null
                                        tcpOut = null
                                        runCatching { dataChannel.close() }
                                        activeBridges.remove(channelLabel)
                                    }
                                }
                        activeBridges[channelLabel] = job
                    }

                    override fun onBufferedAmountChange(previousAmount: Long) {}

                    override fun onStateChange() {
                        val state = dataChannel.state()
                        Log.d(TAG, "DataChannel '$channelLabel' state changed to: $state")

                        if (state == DataChannel.State.OPEN) {
                            startBridge()
                        } else if (state == DataChannel.State.CLOSED ||
                                        state == DataChannel.State.CLOSING
                        ) {
                            activeBridges.remove(channelLabel)?.cancel()
                            runCatching { tcpSocket?.close() }
                            tcpSocket = null
                            tcpOut = null
                        }
                    }

                    override fun onMessage(buffer: DataChannel.Buffer) {
                        val data = buffer.data
                        val bytes = ByteArray(data.remaining())
                        data.get(bytes)

                        val out = tcpOut
                        if (out != null) {
                            try {
                                out.write(bytes)
                                out.flush()
                            } catch (e: Exception) {
                                Log.e(
                                        TAG,
                                        "Failed to write DataChannel bytes to loopback TCP: ${e.message}"
                                )
                                runCatching { tcpSocket?.close() }
                            }
                        } else {
                            earlyQueue.offer(bytes)
                        }
                    }
                }

        dataChannel.registerObserver(observer)
        if (dataChannel.state() == DataChannel.State.OPEN) {
            // Already open at callback time - start bridge immediately!
            observer.startBridge()
        }
    }
}
