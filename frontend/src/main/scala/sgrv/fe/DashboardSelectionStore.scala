package sgrv.fe

import org.scalajs.dom
import scala.util.control.NonFatal

/** Keeps a dashboard's exercise choice in its own browser tab across a reload.
  *
  * Session storage is scoped to a tab, so the display beside the counter and the display in front of the user can
  * choose independently even when they happen to run in the same browser. The exercise definitions themselves are
  * account settings in Firestore; this stores only the id this dashboard currently uses.
  */
private[fe] object DashboardSelectionStore:
  private[fe] val StorageKey = "sgrv.dashboard-exercise"

  def currentTab: Option[dom.Storage] =
    try Option(dom.window.sessionStorage)
    catch
      case NonFatal(error) =>
        dom.console.warn(s"Could not access dashboard exercise storage: ${error.getMessage}")
        None

  def load(storage: dom.Storage): Option[String] =
    try Option(storage.getItem(StorageKey)).map(_.trim).filter(_.nonEmpty)
    catch
      case NonFatal(error) =>
        dom.console.warn(s"Could not read dashboard exercise: ${error.getMessage}")
        None

  def save(storage: dom.Storage, choice: Option[String]): Unit =
    try
      choice match
        case Some(id) => storage.setItem(StorageKey, id)
        case None     => storage.removeItem(StorageKey)
    catch case NonFatal(error) => dom.console.warn(s"Could not save dashboard exercise: ${error.getMessage}")
