package sgrv.fe.live

import com.raquo.airstream.state.Var
import org.scalajs.dom
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.scalajs.js.Thenable.Implicits.*
import scala.util.{Failure, Success}
import sgrv.api.{PeerRole, PeerSignal, PeerSignals}
import sgrv.fe.HttpService
import sgrv.fe.browser.WebRtcInterop
import sgrv.fe.browser.WebRtcInterop.{Candidate, Channel, Peer}
import zio.json.*

/** Direct links between the counting browser and whichever browsers are watching it.
  *
  * The devices are on the same network, so what they have to say to each other need not travel to a server and back. It
  * goes through one while they are being introduced -- an offer, an answer and a handful of candidates, filed under the
  * account's session -- and after that the readings go straight across.
  *
  * That is what removes the problem a server-side relay could not solve: a room held in one server process requires
  * both devices to land in that same process, which nothing about scaling guarantees. Two browsers that have exchanged
  * candidates do not care which instance introduced them, or whether it is still running.
  */
private[fe] object PeerLink:

  /** How often to ask for what the other end has filed while a link is being set up. Stops once one is open. */
  val pollWhileConnectingMillis = 500

  /** How often a counter looks for a watcher that has appeared since. Slower: nothing is waiting on it. */
  val pollWhileIdleMillis = 3000

  private[live] val channelLabel = "cadencecam"

  def available: Boolean = WebRtcInterop.available

  /** A name for one watching device, so its exchange can be told from another's. */
  private[live] def newPeerId(): String =
    f"${js.Math.floor(js.Math.random() * 0x1000000).toLong}%06x${js.Math.floor(js.Math.random() * 0x1000000).toLong}%06x"

private[fe] final class PeerLink(
    http: HttpService,
    role: PeerRole,
    onMessage: String => Unit,
    onOpen: () => Unit = () => (),
    onClosed: () => Unit = () => ()
):
  import PeerLink.*

  /** What this end is doing, for a screen to show. */
  val phase: Var[String] = Var("off")

  /** How many watching devices are reading directly. Always one or none at a watcher. */
  val watchers: Var[Int] = Var(0)

  /** One connection to one other browser.
    *
    * A counter keeps one of these per watching device: WebRTC connects two ends, so three dashboards are three
    * connections, and an offer, an answer and a set of candidates belong to exactly one of them.
    */
  private final class Link(val peerId: String):
    var connection: Option[Peer] = None
    var channel: Option[Channel] = None
    var waiting = Vector.empty[Candidate]
    var remoteReady = false
    var acted = Set.empty[String]
    var received = 0
    var accepted = 0
    var rejected = 0
    var statsTimer = Option.empty[Int]

  private final case class PendingCandidates(atMillis: Double, signals: Vector[PeerSignal])

  private var links = Map.empty[String, Link]
  // A candidate can be filed before its offer. Hold it briefly, without creating an offerless peer that would remain
  // after the attempt fails and the same candidate is replayed by an old cursor.
  private var pendingCandidates = Map.empty[String, PendingCandidates]
  private var cursor: Option[String] = None
  private var polling: Option[Int] = None
  private var wanted = false

  private[live] def connectionCount: Int = links.size
  private[live] def pendingCount: Int = pendingCandidates.size

  /** A watcher's current attempt. A reconnect gets a new name so the counter cannot mistake its new offer for the
    * already-consumed exchange belonging to the broken connection.
    */
  private var mine = newPeerId()

  def isOpen: Boolean = links.values.exists(link => link.channel.exists(_.readyState == "open"))

  /** Sends to every open link. A counter says the same thing to each dashboard; a watcher has only the one. */
  def send(text: String): Boolean =
    val open = links.values.flatMap(_.channel).filter(_.readyState == "open")
    open.foldLeft(false): (sent, channel) =>
      try
        channel.send(text)
        true
      catch case _: Throwable => sent

  def connect(): Unit =
    if PeerLink.available && !wanted then
      wanted = true
      phase.set("connecting")
      role match
        case PeerRole.Watcher =>
          // The watcher offers, under its own name; a counter with nobody watching has nothing to offer.
          startWatcherAttempt()
          poll(pollWhileConnectingMillis)
        case PeerRole.Counter => poll(pollWhileIdleMillis)

  def close(): Unit =
    wanted = false
    phase.set("off")
    stopPolling()
    links.values.foreach(shutDown)
    links = Map.empty
    pendingCandidates = Map.empty
    watchers.set(0)

  private def shutDown(link: Link): Unit =
    stopStats(link)
    link.channel.foreach(one =>
      try one.close()
      catch case _: Throwable => ()
    )
    link.connection.foreach(one =>
      try one.close()
      catch case _: Throwable => ()
    )

  /** The link to one other browser, built on first mention of its name and never twice.
    *
    * Two connections at one end is the failure this had before names existed: one carried ICE and DTLS while the other
    * answered, and the far side attached to the half that had no channel.
    */
  private def start(peerId: String): Link =
    links.get(peerId) match
      case Some(existing) => existing
      case None           =>
        val link = Link(peerId)
        // No servers configured, deliberately. Both devices are on the same network, so the candidates each browser
        // finds for itself are enough; TURN would relay through a server, which is the thing being escaped.
        val peer = WebRtcInterop.peer()
        link.connection = Some(peer)
        links = links.updated(peerId, link)

        peer.onIceCandidate(candidate => file(PeerSignal(role, "candidate", candidate.json, peerId)))
        peer.onIceConnectionStateChange: () =>
          report(link, "ice")
          peer.status.ice match
            case "checking" =>
              snapshotStats(link)
              if link.statsTimer.isEmpty then
                link.statsTimer = Some(dom.window.setInterval(() => snapshotStats(link), 5000))
            case "connected" | "completed" | "disconnected" | "failed" =>
              snapshotStats(link)
              stopStats(link)
            case _ => ()
        peer.onIceGatheringStateChange(() => report(link, "gathering"))
        peer.onConnectionStateChange: () =>
          report(link, "connection")
          peer.status.connection match
            case "failed" | "closed" | "disconnected" => forget(link)
            case _                                    => ()

        role match
          case PeerRole.Watcher =>
            adopt(link, peer.createDataChannel(channelLabel))
            val _ = peer
              .createOffer()
              .flatMap(offer => peer.setLocalDescription(offer).map(_ => offer))
              .map(offer => file(PeerSignal(role, "offer", offer.json, peerId)))
              .recover { case error => report(link, "negotiation-error", error.toString) }
          case PeerRole.Counter =>
            peer.onDataChannel(channel => adopt(link, channel))
        link

  private def forget(link: Link): Unit =
    // A channel close and a peer-state change can report the same failure. Only the first one owns the retry.
    if links.get(link.peerId).contains(link) then
      links = links - link.peerId
      shutDown(link)
      watchers.set(links.values.count(one => one.channel.exists(_.readyState == "open")))
      if !isOpen then
        phase.set(if wanted then "connecting" else "off")
        onClosed()
        if wanted then
          role match
            case PeerRole.Counter => poll(pollWhileIdleMillis)
            case PeerRole.Watcher =>
              startWatcherAttempt()
              poll(pollWhileConnectingMillis)

  private def startWatcherAttempt(): Unit =
    mine = newPeerId()
    val _ = start(mine)

  private def adopt(link: Link, created: Channel): Unit =
    link.channel = Some(created)
    created.onOpen: () =>
      snapshotStats(link)
      watchers.set(links.values.count(one => one.channel.exists(_.readyState == "open")))
      phase.set("direct")
      // A counter keeps looking: another dashboard may still want a link of its own.
      if role == PeerRole.Watcher then stopPolling() else poll(pollWhileIdleMillis)
      onOpen()
    created.onMessage(onMessage)
    created.onClose(() => forget(link))

  /** Files what a link is doing, so a pairing that fails can be read afterwards rather than watched live. */
  private def report(link: Link, what: String, detail: String = ""): Unit =
    link.connection.foreach: peer =>
      val note = WebRtcInterop.diagnosticJson(
        what,
        peer.status,
        link.channel.map(_.readyState).getOrElse("none"),
        links.size,
        link.waiting.size,
        link.received,
        link.accepted,
        link.rejected,
        detail.take(300)
      )
      file(PeerSignal(role, "state", note, link.peerId))

  /** Keep snapshots during ICE checking as well as at failure: some browsers discard pair statistics on close, and the
    * connection-state callback closes the failed peer promptly. The two ends' candidate-pair counters then say whether
    * connectivity checks were sent and whether the other end answered them.
    */
  private def snapshotStats(link: Link): Unit =
    link.connection.foreach: peer =>
      try
        peer
          .iceStatsJson()
          .onComplete:
            case Success(body)  => file(PeerSignal(role, "state", body, link.peerId))
            case Failure(error) => report(link, "stats-error", error.toString)
      catch case error: Throwable => report(link, "stats-error", error.toString)

  private def stopStats(link: Link): Unit =
    link.statsTimer.foreach(dom.window.clearInterval)
    link.statsTimer = None

  private def flush(link: Link, peer: Peer): Unit =
    link.remoteReady = true
    val held = link.waiting
    link.waiting = Vector.empty
    held.foreach(candidate => add(link, peer, candidate))

  private def add(link: Link, peer: Peer, candidate: Candidate): Unit =
    link.received += 1
    try
      val _ = peer
        .addIceCandidate(candidate)
        .map: _ =>
          link.accepted += 1
          report(link, "candidate-added")
        .recover { case error =>
          link.rejected += 1
          report(link, "candidate-rejected", error.toString)
        }
    catch
      case error: Throwable =>
        link.rejected += 1
        report(link, "candidate-rejected", error.toString)

  private def file(outgoing: PeerSignal): Unit =
    // Serialised before the request is built: inside the initialiser, `signal` names its own AbortSignal field.
    val payload = outgoing.toJson
    val init = new dom.RequestInit:
      method = dom.HttpMethod.POST
      headers = js.Dictionary("Content-Type" -> "application/json")
      body = payload
    val _ = http.send(PeerSignal.Path, init)

  private def poll(everyMillis: Int): Unit =
    stopPolling()
    if wanted then polling = Some(dom.window.setInterval(() => collect(), everyMillis.toDouble))

  private def stopPolling(): Unit =
    polling.foreach(dom.window.clearInterval)
    polling = None

  private def collect(): Unit =
    val since = cursor.map(at => s"&since=$at").getOrElse("")
    http
      .get(s"${PeerSignal.Path}?role=$role$since")
      .flatMap(response => response.text())
      .map(_.fromJson[PeerSignals])
      .foreach:
        case Right(PeerSignals(signals, next)) =>
          if next.nonEmpty then cursor = Some(next)
          signals.foreach(receive)
        case Left(_) => ()

  private[live] def receive(signal: PeerSignal): Unit =
    // A watcher hears only about its own exchange; a counter about each of them in turn.
    val forMe = role == PeerRole.Counter || signal.peer == mine
    if forMe && signal.kind != "state" then
      if role == PeerRole.Counter then
        signal.kind match
          case "offer" =>
            val link = start(signal.peer)
            deliver(link, signal)
            pendingCandidates.get(signal.peer).foreach(_.signals.foreach(deliver(link, _)))
            pendingCandidates -= signal.peer
          case "candidate" =>
            links.get(signal.peer) match
              case Some(link) => deliver(link, signal)
              case None       => hold(signal)
          case _ => ()
      else links.get(signal.peer).foreach(deliver(_, signal))

  private def deliver(link: Link, signal: PeerSignal): Unit =
    val fingerprint = s"${signal.kind}:${signal.body.hashCode}"
    if !link.acted.contains(fingerprint) then
      link.acted = link.acted + fingerprint
      apply(link, signal)

  private def hold(signal: PeerSignal): Unit =
    val now = js.Date.now()
    pendingCandidates = pendingCandidates.filter((_, pending) => now - pending.atMillis < 120000)
    val previous = pendingCandidates.get(signal.peer).fold(Vector.empty[PeerSignal])(_.signals)
    pendingCandidates = (pendingCandidates +
      (signal.peer -> PendingCandidates(now, (previous :+ signal).takeRight(16)))).toSeq
      .sortBy(_._2.atMillis)
      .takeRight(32)
      .toMap

  private def apply(link: Link, signal: PeerSignal): Unit =
    link.connection.foreach: peer =>
      val state = peer.signalingState
      signal.kind match
        // Only while this end is still waiting to be told: one arriving later belongs to an attempt that has moved on.
        case "offer" if role == PeerRole.Counter && state == "stable" =>
          val description = WebRtcInterop.Description.parse(signal.body)
          val _ = peer
            .setRemoteDescription(description)
            .map: _ =>
              flush(link, peer)
              report(link, "remote-description")
            .flatMap(_ => peer.createAnswer())
            .flatMap(answer => peer.setLocalDescription(answer).map(_ => answer))
            .map(answer => file(PeerSignal(role, "answer", answer.json, link.peerId)))
            .recover { case error => report(link, "negotiation-error", error.toString) }
        case "answer" if role == PeerRole.Watcher && state == "have-local-offer" =>
          val description = WebRtcInterop.Description.parse(signal.body)
          val _ = peer
            .setRemoteDescription(description)
            .map: _ =>
              flush(link, peer)
              report(link, "remote-description")
            .recover { case error => report(link, "negotiation-error", error.toString) }
        case "candidate" =>
          val candidate = WebRtcInterop.Candidate.parse(signal.body)
          if link.remoteReady then add(link, peer, candidate) else link.waiting = link.waiting :+ candidate
        case _ => ()
