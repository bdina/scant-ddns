package protocol

import java.io.{BufferedInputStream, ByteArrayInputStream, ByteArrayOutputStream, OutputStream}
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.security.{KeyStore, MessageDigest}
import java.security.cert.X509Certificate
import java.util.{Base64, Properties}
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import javax.net.ssl.{KeyManagerFactory, SSLContext, SSLServerSocket, SSLSocket}
import org.junit.runner.RunWith
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatestplus.junit.JUnitRunner
import scala.util.Try

@RunWith(classOf[JUnitRunner])
class EdgeRouterExternalIPProviderSpec extends AnyFlatSpec with Matchers {

  // Self-signed ECDSA P-256 CN=ubnt (no IP SAN) PKCS12 test keystore, valid 100 years, password "testpass".
  private val TestPkcs12Base64: String =
    "MIIEAgIBAzCCA6wGCSqGSIb3DQEHAaCCA50EggOZMIIDlTCCATwGCSqGSIb3DQEHAaCCAS0EggEpMIIBJTCCASEGCyqGSIb3DQEMCgECoIG9MIG6MGYGCSqGSIb3DQEFDTBZMDgGCSqGSIb3DQEFDDArBBTIk7o/gwV0RcbIc0f2YZdN+CB0JQICJxACASAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEGSvYkeZH01gqEZ/20r4d6kEUFuN19S3FvC6mSwnDGwnbdCl8ePCCGdNhWaSg728G4ZvmEQ1Mjyr3G9QKbJfueqiQ3drlVVBl2i9vQqEFku6XY8O7+FvqgTKdj538M3Lug7GMVIwLQYJKoZIhvcNAQkUMSAeHgBlAGQAZwBlAHIAbwB1AHQAZQByAC0AdABlAHMAdDAhBgkqhkiG9w0BCRUxFAQSVGltZSAxNzk3Mzc2NTA4NDQwMIICUQYJKoZIhvcNAQcGoIICQjCCAj4CAQAwggI3BgkqhkiG9w0BBwEwZgYJKoZIhvcNAQUNMFkwOAYJKoZIhvcNAQUMMCsEFAJisU0bunynOuS2iXd5nSY1LnvXAgInEAIBIDAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBKgQQKzHwPt84YTXZOEBleJFi1oCCAcDriedFhvfj1X7vziVRV9OKpPEVlRbKubGZ56BJA1iSZ63y+R0vrqVEkOeDwb75Nuywzna6afD5ppFXQFwcFjBojwL79zD/6iCic7FUmuXnHvjC/iHldBAom1lQWM1WaCTB3lIrTW2M/v3NLsTN7hjOamnQR9Ws43IIt0Q5amOJId2omWbw+Bms2JAWFo1XvC2eoouV8+Ss4q3q+CDZjBzSpD2d8r2OUO0Sm1bHIT87r3T7gA84ey35eqIPYtnihtzJ3iHaAuL5dPjy/jplwdbJ4a650sbnnsHxAAtHcM3hnqq6ig0s0WjccdCugrgNcUaRHSOGYWkjpG/SKijI2mLXHqt/Pq7d8GFW7BhXW0qXqjcagfzVR1TiQ3/xuRPrdx0sLm8Ki3QUmLa+ONxgkqsn2kqtRewAfTIJGJvkmguhwWHWmritMuE2zpIU1F7iN6d1BIkP8Pn3jyRw+ginfCEN0WipNqHsVq7XInuXUB6tnnsw/SwpyMFLQKTOdSAoBx19sJ1MQc+FVEg41bWJd7DaG+a3yhWt1MjE5VIGTKz2impF/4vcxxSudOrIrebey0XmP9YuF5x2MAbuhMUi8Mj/ME0wMTANBglghkgBZQMEAgEFAAQgliuuXUw1aPliG4cnltoge59p8R2D1ZWeBaDWRqRsATsEFMq7VHgkdaWHtYEJ0AcCQYOOdSffAgInEA=="

  private lazy val testServerSsl: (SSLContext, String) = {
    val ks = KeyStore.getInstance("PKCS12")
    val pass = "testpass".toCharArray
    ks.load(new ByteArrayInputStream(Base64.getDecoder.decode(TestPkcs12Base64)), pass)
    val cert = ks.getCertificate("edgerouter-test").asInstanceOf[X509Certificate]
    val sha256 = EdgeRouterConfig.formatSha256(EdgeRouterTls.certificateSha256(cert))
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm)
    kmf.init(ks, pass)
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(kmf.getKeyManagers, null, null)
    (ctx, sha256)
  }

  private final class MockEdgeOsServer(
      initialSession: String = "sess-initial-01"
    , wanInterface: String = "eth5"
    , initialWanCidr: String = "198.51.100.77/24"
    , acceptCredentials: Boolean = true
  ) extends AutoCloseable {
    val loginCount = new AtomicInteger(0)
    val wsCount = new AtomicInteger(0)
    val lastOriginHeader = new AtomicReference[Option[String]](None)
    val lastSubscribeFrame = new AtomicReference[Option[String]](None)
    val activeSession = new AtomicReference[String](initialSession)
    val currentWanCidr = new AtomicReference[String](initialWanCidr)
    private val running = new AtomicBoolean(true)

    private val serverSocket: SSLServerSocket = {
      val (sslCtx, _) = testServerSsl
      val ss = sslCtx.getServerSocketFactory
        .createServerSocket(0, 16, InetAddress.getLoopbackAddress)
        .asInstanceOf[SSLServerSocket]
      ss.setSoTimeout(500)
      ss
    }

    val port: Int = serverSocket.getLocalPort
    val certSha256: String = testServerSsl._2

    private val worker = new Thread(() => {
      while (running.get()) {
        Try(serverSocket.accept().asInstanceOf[SSLSocket]).foreach { sock =>
          val handler = new Thread(() => {
            try {
              sock.setSoTimeout(3000)
              handleConnection(sock)
            } catch {
              case _: Exception => ()
            } finally {
              val _ = Try(sock.close())
            }
          }, "mock-edgeos-conn")
          handler.setDaemon(true)
          handler.start()
        }
      }
    }, "mock-edgeos-accept")
    worker.setDaemon(true)
    worker.start()

    private def handleConnection(sock: SSLSocket): Unit = {
      val in = new BufferedInputStream(sock.getInputStream)
      val out = sock.getOutputStream
      val headBytes = readHttpHeaderBlock(in)
      if (headBytes.nonEmpty) {
        val headerText = new String(headBytes, StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val requestLine = lines.headOption.getOrElse("")
        val headers = lines.drop(1).flatMap { line =>
          val idx = line.indexOf(':')
          if (idx > 0) Some(line.substring(0, idx).trim.toLowerCase -> line.substring(idx + 1).trim)
          else None
        }.toMap

        if (requestLine.startsWith("POST / ")) {
          val contentLen = headers.get("content-length").flatMap(_.toIntOption).getOrElse(0)
          if (contentLen > 0) {
            val _ = in.readNBytes(contentLen)
          }
          val n = loginCount.incrementAndGet()
          if (acceptCredentials) {
            val issued = if (n == 1) initialSession else s"sess-refreshed-$n"
            activeSession.set(issued)
            val resp =
              "HTTP/1.1 303 See Other\r\n" +
                "Location: /\r\n" +
                "Set-Cookie: PHPSESSID=; path=/; HttpOnly; secure\r\n" +
                s"Set-Cookie: PHPSESSID=$issued; path=/; HttpOnly; secure\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            out.write(resp.getBytes(StandardCharsets.ISO_8859_1))
            out.flush()
          } else {
            val resp =
              "HTTP/1.1 200 OK\r\n" +
                "Set-Cookie: PHPSESSID=unauthenticated; path=/\r\n" +
                "Content-Length: 5\r\n" +
                "Connection: close\r\n\r\nlogin"
            out.write(resp.getBytes(StandardCharsets.ISO_8859_1))
            out.flush()
          }
        } else if (requestLine.startsWith("GET /ws/stats ")) {
          val _ = wsCount.incrementAndGet()
          lastOriginHeader.set(headers.get("origin"))
          val cookie = headers.getOrElse("cookie", "")
          val expectedCookie = s"PHPSESSID=${activeSession.get()}"
          if (!cookie.contains(expectedCookie)) {
            val resp = "HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(resp.getBytes(StandardCharsets.ISO_8859_1))
            out.flush()
          } else {
            val wsKey = headers.getOrElse("sec-websocket-key", "")
            val acceptVal = Base64.getEncoder.encodeToString(
              MessageDigest
                .getInstance("SHA-1")
                .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1))
            )
            val upgradeResp =
              "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                s"Sec-WebSocket-Accept: $acceptVal\r\n\r\n"
            out.write(upgradeResp.getBytes(StandardCharsets.ISO_8859_1))
            out.flush()

            val subFrame = readClientTextFrame(in)
            lastSubscribeFrame.set(Some(subFrame))

            val pingJson = """{"system-stats":{"cpu":"2","mem":"18"}}"""
            val ifJson =
              s"""{"interfaces":{"eth0":{"addresses":["192.168.1.1/24"]},"$wanInterface":{"l1up":"true","rx_bytes":12345,"addresses":["192.168.100.2/24","${currentWanCidr.get()}","2001:db8::1/64"]}}}"""
            val combined =
              s"${pingJson.getBytes(StandardCharsets.UTF_8).length}\n$pingJson" +
                s"${ifJson.getBytes(StandardCharsets.UTF_8).length}\n$ifJson"
            writeServerTextFrame(out, combined)
            val _ = Try(in.read())
          }
        }
      }
    }

    private def readHttpHeaderBlock(in: BufferedInputStream): Array[Byte] = {
      val baos = new ByteArrayOutputStream(256)
      var matched = 0
      var done = false
      while (!done) {
        val b = in.read()
        if (b < 0) {
          done = true
        } else {
          baos.write(b)
          matched =
            if (b == '\r' && (matched == 0 || matched == 2)) matched + 1
            else if (b == '\n' && (matched == 1 || matched == 3)) matched + 1
            else if (b == '\r') 1
            else 0
          if (matched == 4) {
            done = true
          }
        }
      }
      baos.toByteArray
    }

    private def readClientTextFrame(in: BufferedInputStream): String = {
      val _ = in.read()
      val b1 = in.read()
      val len7 = b1 & 0x7f
      val payloadLen =
        if (len7 < 126) len7
        else ((in.read() & 0xff) << 8) | (in.read() & 0xff)
      val mask = in.readNBytes(4)
      val payload = in.readNBytes(payloadLen)
      var i = 0
      while (i < payload.length) {
        payload(i) = (payload(i) ^ mask(i & 3)).toByte
        i += 1
      }
      new String(payload, StandardCharsets.UTF_8)
    }

    private def writeServerTextFrame(out: OutputStream, text: String): Unit = {
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      out.write(0x81)
      if (bytes.length < 126) {
        out.write(bytes.length)
      } else {
        out.write(126)
        out.write((bytes.length >>> 8) & 0xff)
        out.write(bytes.length & 0xff)
      }
      out.write(bytes)
      out.flush()
    }

    override def close(): Unit = {
      running.set(false)
      val _ = Try(serverSocket.close())
      worker.join(2000)
    }
  }

  private def buildProps(
      port: Int
    , wanInterface: String = "eth5"
    , sha256: Option[String] = None
    , insecure: Boolean = false
  ): Properties = {
    val p = new Properties()
    val _ = p.setProperty("router.ip", "127.0.0.1")
    val _ = p.setProperty("router.port", port.toString)
    val _ = p.setProperty("router.username", "ddns")
    val _ = p.setProperty("router.password", "super-secret-password")
    val _ = p.setProperty("router.wan.interface", wanInterface)
    sha256.foreach(fp => p.setProperty("router.tls.sha256", fp))
    val _ = p.setProperty("router.tls.insecure", insecure.toString)
    p
  }

  "EdgeRouterJson" should "extract public IPv4 across eth0, eth5 SFP, pppoe0, VLAN, and wrapped output JSON" in {
    val statsJson =
      """{
        |  "interfaces": {
        |    "eth0": {"l1up": "true", "rx_bytes": 999999, "addresses": ["203.0.113.10/24", "2001:db8::1/64"]},
        |    "eth5": {"duplex": "full", "addresses": ["192.168.100.2/24", "198.51.100.42/22", "fe80::1/64"]},
        |    "pppoe0": {"addresses": ["192.0.2.88/32"]},
        |    "eth0.201": {"addresses": ["dhcp", "203.0.113.99/24"]}
        |  }
        |}""".stripMargin

    val _ = EdgeRouterJson.extractWanIpv4(statsJson, "eth0") shouldBe Some(InetAddress.ofLiteral("203.0.113.10"))
    val _ = EdgeRouterJson.extractWanIpv4(statsJson, "eth5") shouldBe Some(InetAddress.ofLiteral("198.51.100.42"))
    val _ = EdgeRouterJson.extractWanIpv4(statsJson, "pppoe0") shouldBe Some(InetAddress.ofLiteral("192.0.2.88"))
    val _ = EdgeRouterJson.extractWanIpv4(statsJson, "eth0.201") shouldBe Some(InetAddress.ofLiteral("203.0.113.99"))

    val wrapped = """{"success":"1","output":{"interfaces":{"eth0":{"ipv4":["203.0.113.55/24"]}}}}"""
    EdgeRouterJson.extractWanIpv4(wrapped, "eth0") shouldBe Some(InetAddress.ofLiteral("203.0.113.55"))
  }

  it should "filter private, CGNAT, link-local, and loopback IPv4 addresses unless allowPrivateIp is enabled" in {
    val privateOnlyJson =
      """{"interfaces":{"eth0":{"addresses":["127.0.0.1/8","169.254.1.1/16","100.64.10.2/10","192.168.100.10/24"]}}}"""

    val _ = EdgeRouterJson.extractWanIpv4(privateOnlyJson, "eth0", allowPrivateIp = false) shouldBe None
    val _ = EdgeRouterJson.extractWanIpv4(privateOnlyJson, "eth0", allowPrivateIp = true) shouldBe
      Some(InetAddress.ofLiteral("100.64.10.2"))

    val mixedJson =
      """{"interfaces":{"eth0":{"addresses":["192.168.100.2/24","203.0.113.77/24"]}}}"""
    EdgeRouterJson.extractWanIpv4(mixedJson, "eth0", allowPrivateIp = true) shouldBe
      Some(InetAddress.ofLiteral("203.0.113.77"))
  }

  it should "return NotInterfaces for non-interface messages and malformed JSON without throwing" in {
    val statsBytes = """{"system-stats":{"cpu":"1"}}""".getBytes(StandardCharsets.UTF_8)
    val _ = EdgeRouterJson.decodeFrame(statsBytes, 0, statsBytes.length, "eth0", allowPrivateIp = false) shouldBe
      EdgeFrameResult.NotInterfaces

    val badBytes = """{"interfaces":{"eth0": [broken""".getBytes(StandardCharsets.UTF_8)
    EdgeRouterJson.decodeFrame(badBytes, 0, badBytes.length, "eth0", allowPrivateIp = false) shouldBe
      EdgeFrameResult.NotInterfaces
  }

  "EdgeRouterFrameDecoder" should "reassemble split UTF-8 chunks, drain coalesced frames, and enforce buffer caps" in {
    val decoder = new EdgeRouterFrameDecoder(maxBufferBytes = 1024)
    val f1 = """{"system-stats":{"note":"WAN — Fiber"}}"""
    val f2 = """{"interfaces":{"eth5":{"addresses":["203.0.113.45/24"]}}}"""
    val wire =
      s"${f1.getBytes(StandardCharsets.UTF_8).length}\n$f1" +
        s"${f2.getBytes(StandardCharsets.UTF_8).length}\n$f2"

    val decoded = scala.collection.mutable.ListBuffer.empty[String]
    val split1 = wire.substring(0, 17)
    val split2 = wire.substring(17, 52)
    val split3 = wire.substring(52)

    val _ = decoder.append(split1) shouldBe true
    decoder.drainFrames { (b, from, to) =>
      val _ = decoded += new String(b, from, to - from, StandardCharsets.UTF_8)
      true
    }
    val _ = decoded.isEmpty shouldBe true

    val _ = decoder.append(split2) shouldBe true
    decoder.drainFrames { (b, from, to) =>
      val _ = decoded += new String(b, from, to - from, StandardCharsets.UTF_8)
      true
    }
    val _ = decoded.toList shouldBe List(f1)

    val _ = decoder.append(split3) shouldBe true
    decoder.drainFrames { (b, from, to) =>
      val _ = decoded += new String(b, from, to - from, StandardCharsets.UTF_8)
      true
    }
    val _ = decoded.toList shouldBe List(f1, f2)

    val smallDecoder = new EdgeRouterFrameDecoder(maxBufferBytes = 32)
    val _ = smallDecoder.append("x" * 40) shouldBe false
    smallDecoder.hasOverflowed shouldBe true
  }

  "EdgeRouterConfig and session cookies" should "parse EdgeOS v1/v2 cookies, validate SHA-256 hex, and redact secrets" in {
    val v2Session = EdgeRouterExternalIPProvider.extractSessionFromCookies(
      Seq(
        "PHPSESSID=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT"
      , "PHPSESSID=abc123def456; path=/; HttpOnly; secure"
      , "X-CSRF-TOKEN=tok999; path=/"
      )
    )
    val _ = v2Session.map(_.sessionId) shouldBe Some("abc123def456")
    val _ = v2Session.map(_.cookieHeader) shouldBe Some("PHPSESSID=abc123def456; X-CSRF-TOKEN=tok999")
    val _ = v2Session.map(_.toString) shouldBe Some("EdgeSession(<redacted>)")

    val v1Session = EdgeRouterExternalIPProvider.extractSessionFromCookies(
      Seq("beaker.session.id=beaker789; Path=/; httponly")
    )
    val _ = v1Session.map(_.sessionId) shouldBe Some("beaker789")

    val goodHex = "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99"
    val _ = EdgeRouterConfig.parseSha256Hex(goodHex).map(_.length) shouldBe Right(32)
    val _ = EdgeRouterConfig.parseSha256Hex("not-valid-hex").isLeft shouldBe true

    val props = buildProps(port = 443, sha256 = Some(goodHex))
    val cfg = EdgeRouterConfig.fromProperties(props)
    val _ = cfg.isRight shouldBe true
    cfg.toOption.map(_.toString).getOrElse("") should not include "super-secret-password"
  }

  "EdgeRouterExternalIPProvider (127.0.0.1 TLS/WSS)" should "authenticate, pin SHA-256, reuse session, and re-authenticate on expiry" in {
    val server = new MockEdgeOsServer()
    try {
      val props = buildProps(port = server.port, wanInterface = "eth5", sha256 = Some(server.certSha256))
      val provider = EdgeRouterExternalIPProvider(() => props)

      // First lookup logs in via POST / and fetches eth5 public IPv4 via WSS /ws/stats
      val _ = provider.address() shouldBe Some(InetAddress.ofLiteral("198.51.100.77"))
      val _ = server.loginCount.get() shouldBe 1
      val _ = server.wsCount.get() shouldBe 1
      val _ = server.lastOriginHeader.get() shouldBe Some(s"https://127.0.0.1:${server.port}")
      val _ = server.lastSubscribeFrame.get().getOrElse("") should include(""""SESSION_ID":"sess-initial-01"""")

      // Second lookup reuses cached session (still 1 login, 2 WS queries)
      val _ = provider.address() shouldBe Some(InetAddress.ofLiteral("198.51.100.77"))
      val _ = server.loginCount.get() shouldBe 1
      val _ = server.wsCount.get() shouldBe 2

      // Simulate server-side session expiry and WAN IP rotation
      server.activeSession.set("server-rotated-old-session-away")
      server.currentWanCidr.set("203.0.113.88/24")

      val _ = provider.address() shouldBe Some(InetAddress.ofLiteral("203.0.113.88"))
      server.loginCount.get() shouldBe 2
    } finally {
      server.close()
    }
  }

  it should "fail closed on mismatched SHA-256 pin, untrusted SystemCa self-signed cert, and rejected credentials" in {
    val server = new MockEdgeOsServer()
    try {
      val wrongPin = "00:" * 31 + "00"
      val badPinProvider = EdgeRouterExternalIPProvider(() => buildProps(port = server.port, sha256 = Some(wrongPin)))
      val _ = badPinProvider.address() shouldBe None
      val _ = server.loginCount.get() shouldBe 0

      val systemCaProvider = EdgeRouterExternalIPProvider(() => buildProps(port = server.port, sha256 = None, insecure = false))
      val _ = systemCaProvider.address() shouldBe None
      val _ = server.loginCount.get() shouldBe 0
    } finally {
      server.close()
    }

    val badAuthServer = new MockEdgeOsServer(acceptCredentials = false)
    try {
      val provider = EdgeRouterExternalIPProvider(() => buildProps(port = badAuthServer.port, insecure = true))
      val _ = provider.address() shouldBe None
      val _ = badAuthServer.loginCount.get() shouldBe 1
      badAuthServer.wsCount.get() shouldBe 0
    } finally {
      badAuthServer.close()
    }
  }
}
