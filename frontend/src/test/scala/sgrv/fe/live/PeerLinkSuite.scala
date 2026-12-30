package sgrv.fe.live

import munit.FunSuite
import sgrv.api.{PeerRole, PeerSignal}
import sgrv.fe.HttpService

class PeerLinkSuite extends FunSuite:
  test("a candidate without its offer does not create a counter peer"):
    val counter = PeerLink(HttpService(() => ()), PeerRole.Counter, _ => ())
    val candidate = PeerSignal(PeerRole.Watcher, "candidate", "{}", "watcher-1")

    counter.receive(candidate)

    assertEquals(counter.connectionCount, 0)
    assertEquals(counter.pendingCount, 1)
