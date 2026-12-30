package sgrv.fe

import munit.FunSuite
import org.scalajs.dom
import scala.scalajs.js

class DashboardSelectionStoreSuite extends FunSuite:
  private def storage(): dom.Storage =
    val data = js.Dictionary.empty[String]
    js.Dynamic
      .literal(
        getItem = ((key: String) => data.getOrElse(key, null)): js.Function1[String, String],
        setItem = ((key: String, value: String) => data(key) = value): js.Function2[String, String, Unit],
        removeItem = ((key: String) => { val _ = data.remove(key) }): js.Function1[String, Unit]
      )
      .asInstanceOf[dom.Storage]

  test("a dashboard recovers its own exercise after a reload and can clear it"):
    val tab = storage()

    assertEquals(DashboardSelectionStore.load(tab), None)
    DashboardSelectionStore.save(tab, Some("cycle"))
    assertEquals(DashboardSelectionStore.load(tab), Some("cycle"))
    DashboardSelectionStore.save(tab, None)
    assertEquals(DashboardSelectionStore.load(tab), None)

  test("two dashboard tabs keep independent exercise choices"):
    val front = storage()
    val filmed = storage()

    DashboardSelectionStore.save(front, Some("curl"))
    DashboardSelectionStore.save(filmed, Some("cycle"))

    assertEquals(DashboardSelectionStore.load(front), Some("curl"))
    assertEquals(DashboardSelectionStore.load(filmed), Some("cycle"))
