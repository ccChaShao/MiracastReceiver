package top.jast.miracastreceiver.dlna

import android.content.ContextWrapper
import androidx.media3.common.PlaybackException
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaPlaybackStabilityTest {
    @Test fun setNextAvTransportUriQueuesWithoutInterruptingCurrentPlayback() {
        val renderer = DlnaMediaRenderer()
        var setUriCalls = 0
        var qualityCalls = 0
        renderer.onSetUri = { _, _ -> setUriCalls++ }
        renderer.onQualityUriChanged = { qualityCalls++ }

        renderer.setAVTransportURI("http://sender/ep1.mp4", "<dc:title>Ep1</dc:title>")
        val session1 = renderer.getMediaSessionId()
        renderer.onPlayerPosition(session1, 420_000L, 1_200_000L, isPlaying = true)

        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device",
            "Test receiver", "Test", "TV", "127.0.0.1"
        )
        val output = ByteArrayOutputStream()
        val method = UpnpHttpServer::class.java.getDeclaredMethod(
            "handleAvTransportControl",
            OutputStream::class.java, String::class.java, Map::class.java
        ).apply { isAccessible = true }
        method.invoke(
            server,
            output,
            "<InstanceID>0</InstanceID><NextURI>http://sender/ep2.mp4?a=1&amp;b=2</NextURI>" +
                "<NextURIMetaData>&lt;dc:title&gt;Ep2&lt;/dc:title&gt;</NextURIMetaData>",
            mapOf("SOAPAction" to "\"urn:schemas-upnp-org:service:AVTransport:1#SetNextAVTransportURI\"")
        )

        assertEquals(1, setUriCalls)
        assertEquals(0, qualityCalls)
        assertEquals(session1, renderer.getMediaSessionId())
        assertEquals("http://sender/ep1.mp4", renderer.getState().uri)
        assertEquals(420_000L, renderer.getState().position)
        assertEquals("http://sender/ep2.mp4?a=1&b=2", renderer.getState().nextUri)

        val mediaOut = ByteArrayOutputStream()
        method.invoke(
            server,
            mediaOut,
            "<InstanceID>0</InstanceID>",
            mapOf("SOAPAction" to "\"urn:schemas-upnp-org:service:AVTransport:1#GetMediaInfo\"")
        )
        val xml = mediaOut.toString("UTF-8").substringAfter("\r\n\r\n")
        val doc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(xml.byteInputStream())
        assertEquals("http://sender/ep2.mp4?a=1&b=2", doc.getElementsByTagName("NextURI").item(0).textContent)

        assertFalse(renderer.advanceToNextUri(session1 - 1))
        assertTrue(renderer.advanceToNextUri(session1))
        assertEquals(2, setUriCalls)
        assertEquals("http://sender/ep2.mp4?a=1&b=2", renderer.getState().uri)
        assertEquals("", renderer.getState().nextUri)
    }

    @Test fun bufferingReportsTransitioningInsteadOfPaused() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI("http://sender/video.mp4", "")
        val session = renderer.getMediaSessionId()

        renderer.onPlayerPosition(session, 300_000L, 900_000L, isPlaying = false, isBuffering = true)
        assertEquals(DlnaMediaRenderer.TransportState.TRANSITIONING, renderer.getState().transportState)

        renderer.onPlayerPosition(session, 301_000L, 900_000L, isPlaying = true, isBuffering = false)
        assertEquals(DlnaMediaRenderer.TransportState.PLAYING, renderer.getState().transportState)

        renderer.onPlayerPosition(session, 302_000L, 900_000L, isPlaying = false, isBuffering = false)
        assertEquals(DlnaMediaRenderer.TransportState.PAUSED_PLAYBACK, renderer.getState().transportState)
    }

    @Test fun seekIgnoresInvalidTargetAndNonTimeUnitInsteadOfJumpingToZero() {
        val renderer = DlnaMediaRenderer()
        val seeks = mutableListOf<Long>()
        renderer.onSeek = { seeks += it }
        renderer.setAVTransportURI("http://sender/video.mp4", "")
        val session = renderer.getMediaSessionId()
        renderer.onPlayerPosition(session, 300_000L, 900_000L, isPlaying = true)

        renderer.seek("NOT_IMPLEMENTED", "REL_TIME")
        renderer.seek("", "REL_TIME")
        renderer.seek("bad-time", "REL_TIME")
        renderer.seek("-00:00:10", "REL_TIME")
        renderer.seek("1", "TRACK_NR")
        assertTrue(seeks.isEmpty())
        assertEquals(300_000L, renderer.getState().position)

        renderer.seek("00:05:30", "REL_TIME")
        renderer.seek("06:15", "ABS_TIME")
        renderer.seek("45.5", "")
        assertEquals(listOf(330_000L, 375_000L, 45_500L), seeks)
    }

    @Test fun commandQueueBuffersEarlyCommandsUntilPlayerReady() {
        val queue = DlnaCommandQueue<String>()
        queue.beginSession(10L)

        assertFalse(queue.enqueueOrReady(9L, "stale"))
        assertFalse(queue.enqueueOrReady(10L, "PLAY"))
        assertFalse(queue.enqueueOrReady(10L, "SEEK:300000"))

        assertTrue(queue.markReady(9L).isEmpty())
        assertEquals(listOf("PLAY", "SEEK:300000"), queue.markReady(10L))
        assertTrue(queue.enqueueOrReady(10L, "SEEK:310000"))

        queue.beginSession(11L)
        assertFalse(queue.enqueueOrReady(10L, "late"))
        assertFalse(queue.enqueueOrReady(11L, "SEEK:1000"))
        assertEquals(listOf("SEEK:1000"), queue.markReady(11L))
    }

    @Test fun httpServerReadsMultibyteUtf8SoapBodyByByteLength() {
        val renderer = DlnaMediaRenderer()
        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device",
            "Test receiver", "Test", "TV", "127.0.0.1", port = 0
        )
        val socketField = UpnpHttpServer::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
        server.start()
        try {
            var listener: ServerSocket? = null
            for (attempt in 0..200) {
                listener = socketField.get(server) as? ServerSocket
                if (listener != null) break
                Thread.sleep(10)
            }
            val port = requireNotNull(listener).localPort
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>http://sender/中文视频.mp4</CurrentURI>
      <CurrentURIMetaData>&lt;dc:title&gt;中文标题测试第一集&lt;/dc:title&gt;</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>""".toByteArray(Charsets.UTF_8)
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 4000
                val request = "POST /control/AVTransport HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "SOAPAction: \"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"\r\n" +
                    "Content-Length: ${body.size}\r\n\r\n"
                client.getOutputStream().apply {
                    write(request.toByteArray(Charsets.UTF_8))
                    write(body)
                    flush()
                }
                val responseLine = client.getInputStream().bufferedReader().readLine()
                assertTrue(responseLine.startsWith("HTTP/1.1 200"))
            }
            assertEquals("http://sender/中文视频.mp4", renderer.getState().uri)
            assertTrue(renderer.getState().metadata.contains("中文标题测试第一集"))
        } finally {
            server.stop()
        }
    }

    @Test fun duplicateSetAvTransportUriDuringActivePlaybackKeepsSessionAndPosition() {
        val renderer = DlnaMediaRenderer()
        var setUriCalls = 0
        renderer.onSetUri = { _, _ -> setUriCalls++ }

        renderer.setAVTransportURI("http://sender/movie.mp4?token=1", "<dc:title>Old</dc:title>")
        val session1 = renderer.getMediaSessionId()
        renderer.onPlayerPosition(session1, 420_000L, 1_800_000L, isPlaying = true)

        renderer.setAVTransportURI("http://sender/movie.mp4?token=1", "<dc:title>New</dc:title>")
        assertEquals(1, setUriCalls)
        assertEquals(session1, renderer.getMediaSessionId())
        assertEquals(420_000L, renderer.getState().position)
        assertEquals(DlnaMediaRenderer.TransportState.PLAYING, renderer.getState().transportState)
        assertEquals("<dc:title>New</dc:title>", renderer.getState().metadata)

        renderer.stop()
        renderer.setAVTransportURI("http://sender/movie.mp4?token=1", "")
        assertEquals(2, setUriCalls)
        assertTrue(renderer.getMediaSessionId() > session1)
        assertEquals(0L, renderer.getState().position)
    }

    @Test fun emptySetAvTransportUriDoesNotInterruptActivePlayback() {
        val renderer = DlnaMediaRenderer()
        renderer.setAVTransportURI("http://sender/movie.mp4", "")
        val session1 = renderer.getMediaSessionId()
        renderer.onPlayerPosition(session1, 300_000L, 1_200_000L, isPlaying = true)

        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device",
            "Test receiver", "Test", "TV", "127.0.0.1"
        )
        val output = ByteArrayOutputStream()
        val method = UpnpHttpServer::class.java.getDeclaredMethod(
            "handleAvTransportControl",
            OutputStream::class.java, String::class.java, Map::class.java
        ).apply { isAccessible = true }
        method.invoke(
            server,
            output,
            "<InstanceID>0</InstanceID><CurrentURI></CurrentURI><CurrentURIMetaData></CurrentURIMetaData>",
            mapOf("SOAPAction" to "\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"")
        )

        assertTrue(output.toString("UTF-8").contains("<errorCode>402</errorCode>"))
        assertEquals(session1, renderer.getMediaSessionId())
        assertEquals("http://sender/movie.mp4", renderer.getState().uri)
        assertEquals(300_000L, renderer.getState().position)
        assertEquals(DlnaMediaRenderer.TransportState.PLAYING, renderer.getState().transportState)
    }

    @Test fun pendingSeekPositionNotOverwrittenByStalePlayerReports() {
        var nowMs = 1_000L
        val renderer = DlnaMediaRenderer().apply { clockMs = { nowMs } }
        renderer.setAVTransportURI("http://sender/video.mp4", "")
        val session = renderer.getMediaSessionId()

        renderer.seek("00:10:00", "REL_TIME")
        assertEquals(600_000L, renderer.getState().position)

        nowMs = 1_500L
        renderer.onPlayerPosition(session, 0L, 0L, isPlaying = false, isBuffering = true)
        assertEquals(600_000L, renderer.getState().position)
        assertEquals(DlnaMediaRenderer.TransportState.TRANSITIONING, renderer.getState().transportState)

        nowMs = 2_500L
        renderer.onPlayerPosition(session, 599_000L, 1_800_000L, isPlaying = true, isBuffering = false)
        assertEquals(599_000L, renderer.getState().position)
        assertEquals(1_800_000L, renderer.getState().duration)
        assertEquals(DlnaMediaRenderer.TransportState.PLAYING, renderer.getState().transportState)

        renderer.seek("00:20:00", "REL_TIME")
        nowMs = 10_000L
        renderer.onPlayerPosition(session, 605_000L, 1_800_000L, isPlaying = true, isBuffering = false)
        assertEquals(605_000L, renderer.getState().position)
    }

    @Test fun soapParserHandlesCdataAttributesAndSelfClosingEmptyTags() {
        val cdataXml = "<CurrentURI><![CDATA[http://sender/a.mp4?x=1&y=2]]></CurrentURI>"
        assertEquals("http://sender/a.mp4?x=1&y=2", SoapParser.extractTagValue(cdataXml, "CurrentURI"))

        val attrXml = "<u:Seek><Unit xmlns=\"\">REL_TIME</Unit><Target xmlns=\"\">00:08:15</Target></u:Seek>"
        assertEquals("REL_TIME", SoapParser.extractTagValue(attrXml, "Unit"))
        assertEquals("00:08:15", SoapParser.extractTagValue(attrXml, "Target"))

        val selfClosingXml = "<u:SetNextAVTransportURI><InstanceID>0</InstanceID><NextURI/><NextURIMetaData>meta</NextURIMetaData></u:SetNextAVTransportURI>"
        assertEquals("", SoapParser.extractTagValue(selfClosingXml, "NextURI"))
        assertEquals("meta", SoapParser.extractTagValue(selfClosingXml, "NextURIMetaData"))
    }

    @Test fun httpServerHandlesChunkedTransferEncodingAndExpectContinue() {
        val renderer = DlnaMediaRenderer()
        val server = UpnpHttpServer(
            ContextWrapper(null), renderer, "test-device",
            "Test receiver", "Test", "TV", "127.0.0.1", port = 0
        )
        val socketField = UpnpHttpServer::class.java.getDeclaredField("serverSocket").apply { isAccessible = true }
        server.start()
        try {
            var listener: ServerSocket? = null
            for (attempt in 0..200) {
                listener = socketField.get(server) as? ServerSocket
                if (listener != null) break
                Thread.sleep(10)
            }
            val port = requireNotNull(listener).localPort
            val body = """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
  <s:Body>
    <u:SetAVTransportURI xmlns:u="urn:schemas-upnp-org:service:AVTransport:1">
      <InstanceID>0</InstanceID>
      <CurrentURI>http://sender/分块视频.mp4</CurrentURI>
      <CurrentURIMetaData>&lt;dc:title&gt;分块标题&lt;/dc:title&gt;</CurrentURIMetaData>
    </u:SetAVTransportURI>
  </s:Body>
</s:Envelope>""".toByteArray(Charsets.UTF_8)
            val part1 = body.copyOfRange(0, body.size / 2)
            val part2 = body.copyOfRange(body.size / 2, body.size)
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 4000
                val out = client.getOutputStream()
                val reader = client.getInputStream().bufferedReader()
                val headers = "POST /control/AVTransport HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:$port\r\n" +
                    "SOAPAction: \"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\"\r\n" +
                    "Expect: 100-continue\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n"
                out.write(headers.toByteArray(Charsets.UTF_8))
                out.flush()

                val continueLine = reader.readLine()
                assertTrue(continueLine.startsWith("HTTP/1.1 100"))
                reader.readLine()

                out.write("${part1.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                out.write(part1)
                out.write("\r\n${part2.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
                out.write(part2)
                out.write("\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()

                val statusLine = reader.readLine()
                assertTrue(statusLine.startsWith("HTTP/1.1 200"))
            }
            assertEquals("http://sender/分块视频.mp4", renderer.getState().uri)
            assertTrue(renderer.getState().metadata.contains("分块标题"))
        } finally {
            server.stop()
        }
    }

    @Test fun dlnaPlaybackRecoveryDistinguishesPrematureEndAndTransientIoErrors() {
        assertTrue(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = true, isLive = false, positionMs = 300_000L, durationMs = 1_800_000L, attemptsUsed = 0
            )
        )
        assertFalse(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = true, isLive = false, positionMs = 1_795_000L, durationMs = 1_800_000L, attemptsUsed = 0
            )
        )
        assertFalse(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = true, isLive = true, positionMs = 300_000L, durationMs = 1_800_000L, attemptsUsed = 0
            )
        )
        assertFalse(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = false, isLive = false, positionMs = 300_000L, durationMs = 1_800_000L, attemptsUsed = 0
            )
        )
        assertFalse(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = true, isLive = false, positionMs = 10_000L, durationMs = 30_000L, attemptsUsed = 0
            )
        )
        assertFalse(
            DlnaPlaybackRecovery.shouldRecoverPrematureEnd(
                isSeekable = true, isLive = false, positionMs = 300_000L, durationMs = 1_800_000L,
                attemptsUsed = DlnaPlaybackRecovery.MAX_RECOVERY_ATTEMPTS
            )
        )

        assertTrue(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertTrue(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED))
        assertTrue(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 503))
        assertFalse(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 404))
        assertFalse(DlnaPlaybackRecovery.isRecoverableIoError(PlaybackException.ERROR_CODE_DECODING_FAILED))
    }

    @Test fun jumpDebugTrackerReportsSessionReplacementAndInPlaceJumps() {
        DlnaJumpDebugTracker.resetForTest()
        try {
            var nowMs = 10_000L
            DlnaJumpDebugTracker.clockMs = { nowMs }

            assertEquals(
                null,
                DlnaJumpDebugTracker.checkMediaStartJumpToZero(
                    uri = "http://cdn.example.com/v/ep1.mp4?token=aaa",
                    initialPositionMs = 0L,
                    trigger = "onCreate"
                )
            )

            nowMs = 15_000L
            DlnaJumpDebugTracker.recordPlaybackProgress(
                uri = "http://cdn.example.com/v/ep1.mp4?token=aaa",
                positionMs = 600_000L,
                durationMs = 1_800_000L
            )
            nowMs = 16_000L
            DlnaJumpDebugTracker.recordEvent("SOAP:SetAVTransportURI")

            val sessionRestartTip = DlnaJumpDebugTracker.checkMediaStartJumpToZero(
                uri = "http://cdn.example.com/v/ep1.mp4?token=bbb",
                initialPositionMs = 0L,
                trigger = "onCreate"
            )
            assertTrue(sessionRestartTip != null)
            assertTrue(sessionRestartTip!!.contains("samePathDiffQuery"))
            assertTrue(sessionRestartTip.contains("10:00 -> 00:00"))
            assertTrue(sessionRestartTip.contains("SOAP:SetAVTransportURI"))

            nowMs = 20_000L
            val inPlaceTip = DlnaJumpDebugTracker.checkInPlaceJumpToZero(
                fromPositionMs = 300_000L,
                toPositionMs = 0L,
                durationMs = 1_800_000L,
                trigger = "ExoDiscontinuity(INTERNAL)"
            )
            assertTrue(inPlaceTip != null)
            assertTrue(inPlaceTip!!.contains("ExoDiscontinuity(INTERNAL)"))
            assertTrue(inPlaceTip.contains("05:00 -> 00:00"))

            nowMs = 25_000L
            DlnaJumpDebugTracker.markLocalBackExit()
            assertEquals(
                null,
                DlnaJumpDebugTracker.checkMediaStartJumpToZero(
                    uri = "http://cdn.example.com/v/ep1.mp4?token=ccc",
                    initialPositionMs = 0L,
                    trigger = "onCreate"
                )
            )
        } finally {
            DlnaJumpDebugTracker.resetForTest()
        }
    }
}
