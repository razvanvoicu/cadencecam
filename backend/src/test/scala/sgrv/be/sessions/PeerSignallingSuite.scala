package sgrv.be.sessions

import com.google.cloud.Timestamp
import sgrv.api.{LiveCommand, PeerRole, PeerSignal, PeerSignals}
import sgrv.be.core.{AccessPolicy, CapabilityRegistry, PluginStatus, RouteDiscovery}
import zio.*
import zio.json.*
import java.time.Instant

class PeerSignallingSuite extends munit.FunSuite:

  private def run[A](effect: ZIO[Any, Any, A]): A =
    Unsafe.unsafe { implicit unsafe =>
      Runtime.default.unsafe
        .run(effect.mapError(error => new RuntimeException(error.toString)))
        .getOrThrowFiberFailure()
    }

  test("the signalling route is discovered on the classpath"):
    // A plugin can compile and never be scanned, in which case both browsers post into a 404 and simply never pair.
    val statuses = run(RouteDiscovery.discover(CapabilityRegistry.empty))

    val skipped = statuses.collectFirst:
      case PluginStatus.Skipped(PeerSignalling.id, _, missing) => missing.map(_.id).toSet

    assertEquals(skipped, Some(Set("firestore", "session-store")))

  test("the route is claimed where the browsers post it"):
    assertEquals(PeerSignal.Path, "/live/signal")

  test("only a signed-in caller may use the post box"):
    // Both ends resolve the session from being signed in, so nothing in a request says whose exchange it is.
    assertEquals(PeerSignalling.accessPolicy, AccessPolicy.Authenticated)

  test("a signal survives the round trip through JSON"):
    val signal = PeerSignal(PeerRole.Watcher, "offer", """{"type":"offer","sdp":"v=0…"}""")

    assertEquals(signal.toJson.fromJson[PeerSignal], Right(signal))
    assert("""{"from":"Watcher","kind":"offer","body":"b","extra":1}""".fromJson[PeerSignal].isLeft)

  test("an empty post box reads as empty rather than as a failure"):
    assertEquals(PeerSignals().toJson.fromJson[PeerSignals], Right(PeerSignals(Seq.empty, "")))

  test("live commands use the JSON representation understood by native counters"):
    val capture: LiveCommand = LiveCommand.CaptureTrace(Some("dashboard"))
    val selection: LiveCommand = LiveCommand.SelectExercise(Some("cycle"))
    assertEquals(LiveCommand.Start.toJson, """{"Start":{}}""")
    assertEquals(LiveCommand.Stop.toJson, """{"Stop":{}}""")
    assertEquals(LiveCommand.DashboardStopped.toJson, """{"DashboardStopped":{}}""")
    assertEquals(selection.toJson, """{"SelectExercise":{"exerciseId":"cycle"}}""")
    assertEquals(LiveCommand.Reset.toJson, """{"Reset":{}}""")
    assertEquals(
      capture.toJson,
      """{"CaptureTrace":{"note":"dashboard"}}"""
    )

  test("the watcher offers and the counter answers"):
    assertEquals(PeerRole.values.map(_.toString).toSeq, Seq("Watcher", "Counter"))

  private val noon = Instant.parse("2026-11-04T12:00:00Z")
  private def page(at: Instant, from: String, many: Int): Seq[(String, Instant)] =
    (0 until many).map(step => from -> at.plusMillis(step.toLong))

  test("a read starts where the caller left off"):
    val recent = noon.minusSeconds(30)

    assertEquals(AccountSessions.readFloor(Some(recent), noon), recent)

  test("a reader which has fallen behind the window is brought back to it"):
    // The failure this exists for. A cursor only moves when there is something to move it past, so one left behind the
    // window stays there: the reader takes the same stale page for ever while every fresh offer piles up beyond it.
    val stranded = noon.minus(AccountSessions.peerWindow).minusSeconds(600)

    assertEquals(AccountSessions.readFloor(Some(stranded), noon), noon.minus(AccountSessions.peerWindow))
    assertEquals(AccountSessions.readFloor(None, noon), noon.minus(AccountSessions.peerWindow))

  test("the cursor moves past what was handed over, and no further"):
    // Not past the caller's own newest message: when the two ends file in the same instant, that would step over the
    // answer being waited for, and it would never be handed on.
    val theirs = noon.plusMillis(10)
    val read = Seq("Counter" -> noon, "Watcher" -> theirs, "Counter" -> noon.plusMillis(20))

    assertEquals(AccountSessions.nextCursor(read, "Counter", noon.minusSeconds(1)), theirs)

  test("a Firestore signal cursor preserves the sub-millisecond timestamp"):
    val posted = Instant.parse("2026-11-04T12:00:00.123456Z")
    val stored = Timestamp.ofTimeSecondsAndNanos(posted.getEpochSecond, posted.getNano)
    val cursor = AccountSessions.signalInstant(stored)

    assertEquals(cursor, posted)
    assertEquals(AccountSessions.nextCursor(Seq("Watcher" -> cursor), "Counter", noon), posted)
    assert(cursor.isAfter(posted.truncatedTo(java.time.temporal.ChronoUnit.MILLIS)))

  test("a full page of the caller's own messages does not strand it"):
    // Precisely what stopped a dashboard pairing: the mailbox held a drift of one end's own messages, the page filled
    // with them, and the cursor was handed back unchanged -- so the next read took the same page, for ever.
    val mine = page(noon, "Counter", AccountSessions.peerPage)
    val floor = noon.minusSeconds(1)

    assertEquals(AccountSessions.nextCursor(mine, "Counter", floor), mine.map(_._2).max)

  test("a page which is not full leaves the cursor alone"):
    // It may still be growing, and the message that completes it can land in the instant a step forward would skip.
    val mine = page(noon, "Counter", AccountSessions.peerPage - 1)
    val floor = noon.minusSeconds(1)

    assertEquals(AccountSessions.nextCursor(mine, "Counter", floor), floor)

  test("an empty page leaves the cursor alone"):
    assertEquals(AccountSessions.nextCursor(Seq.empty, "Counter", noon), noon)

  test("diagnostics are filed apart from the exchange, and an offer tidies up behind it"):
    // The volume is the point: one diagnostic per ICE, gathering and connection change against one offer, one answer
    // and a handful of candidates. Reading them as part of the exchange is what let them bury it.
    assert(PeerSignalling.isDiagnostic("state"))
    assert(!PeerSignalling.isDiagnostic("offer"))
    assert(!PeerSignalling.isDiagnostic("answer"))
    assert(!PeerSignalling.isDiagnostic("candidate"))
    assert(PeerSignalling.opensAnAttempt("offer"))
    assert(!PeerSignalling.opensAnAttempt("answer"))

  test("a counter buried under its own diagnostics still reaches the offer waiting behind them"):
    // The shape read back from the account this was diagnosed on: 63 of the counter's own messages and one of the
    // watcher's, then a page of nothing but the counter's own, and an offer beyond the end of it.
    val start = noon
    val first = Seq("Watcher" -> start) ++ page(start.plusMillis(1), "Counter", AccountSessions.peerPage - 1)
    val afterFirst = AccountSessions.nextCursor(first, "Counter", start.minusSeconds(1))
    assertEquals(afterFirst, start, "the one message from the other end is what the first read consumes")

    val second = page(afterFirst.plusMillis(1), "Counter", AccountSessions.peerPage)
    val afterSecond = AccountSessions.nextCursor(second, "Counter", afterFirst)
    assert(afterSecond.isAfter(afterFirst), "a page of its own messages must not park the counter in the past")

    val offer = second.map(_._2).max.plusMillis(1)
    assertEquals(
      AccountSessions.nextCursor(Seq("Watcher" -> offer), "Counter", afterSecond),
      offer,
      "and the offer filed after them is then read"
    )
