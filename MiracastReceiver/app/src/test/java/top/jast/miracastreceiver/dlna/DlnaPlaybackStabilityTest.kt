package top.jast.miracastreceiver.dlna

import android.content.ContextWrapper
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
}
