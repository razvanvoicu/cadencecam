package sgrv.e2e

import java.time.Duration
import org.openqa.selenium.{By, WebDriver}
import org.openqa.selenium.chrome.{ChromeDriver, ChromeOptions}
import org.openqa.selenium.support.ui.{ExpectedConditions, WebDriverWait}
import scala.jdk.CollectionConverters.*

/** Checks the actual web-to-web data channel with two browser sessions of one invitation account.
  *
  * Run against a local backend and Firestore emulator with E2E_INVITATION_USERNAME and E2E_INVITATION_CODE set. The
  * ordinary signed-out E2E run skips this test because it has no invitation credentials.
  */
class WebCounterConnectionE2ESuite extends munit.FunSuite:
  private val baseUrl = sys.props
    .get("e2e.baseUrl")
    .orElse(sys.env.get("E2E_BASE_URL"))
    .getOrElse(throw new IllegalStateException("E2E_BASE_URL is not configured"))

  private def browser(): ChromeDriver =
    val options = new ChromeOptions()
    options.addArguments("--headless=new", "--use-fake-ui-for-media-stream", "--use-fake-device-for-media-stream")
    new ChromeDriver(options)

  private def waitFor(driver: ChromeDriver): WebDriverWait = new WebDriverWait(driver, Duration.ofSeconds(30))

  private def login(driver: ChromeDriver, username: String, code: String): Unit =
    driver.get(baseUrl)
    val wait = waitFor(driver)
    val invitationButton = wait
      .until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".login-choices")))
      .findElements(By.cssSelector("button.login-button"))
      .asScala
      .find(_.getText == "Sign in with an invitation")
      .getOrElse(fail("Invitation sign-in is unavailable"))
    invitationButton.click()
    val fields = wait
      .until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".invitation-login")))
      .findElements(By.cssSelector("input"))
      .asScala
    fields.head.sendKeys(username)
    fields(1).sendKeys(code)
    driver.findElement(By.cssSelector(".invitation-submit")).click()
    val _ = wait.until(
      ExpectedConditions.or(
        ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".screen.acquirer")),
        ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".mode-choices"))
      )
    )

  private def counterClaimed(driver: ChromeDriver): Boolean =
    driver.executeAsyncScript(
      """const done = arguments[arguments.length - 1];
        |fetch('/live/acquirer').then(response => response.json())
        |  .then(value => done(value.acquiring === true)).catch(() => done(false));""".stripMargin
    ) == java.lang.Boolean.TRUE

  test("a web dashboard receives readings and controls a web counter"):
    val username = sys.env.get("E2E_INVITATION_USERNAME")
    val code = sys.env.get("E2E_INVITATION_CODE")
    assume(username.nonEmpty && code.nonEmpty, "No local invitation supplied for the web connection test")

    var counter: ChromeDriver = null
    var dashboard: ChromeDriver = null
    try
      counter = browser()
      login(counter, username.get, code.get)
      if counter.findElements(By.cssSelector(".screen.acquirer")).isEmpty then
        waitFor(counter).until(ExpectedConditions.elementToBeClickable(By.cssSelector(".mode-acquirer"))).click()
      val _ = waitFor(counter).until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".screen.acquirer")))
      val _ = waitFor(counter).until((_: WebDriver) => java.lang.Boolean.valueOf(counterClaimed(counter)))

      dashboard = browser()
      login(dashboard, username.get, code.get)
      waitFor(dashboard).until(ExpectedConditions.elementToBeClickable(By.cssSelector(".mode-dashboard"))).click()
      val _ =
        waitFor(dashboard).until(ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".screen.dashboard")))
      val _ = waitFor(dashboard).until(
        ExpectedConditions.textToBePresentInElementLocated(By.cssSelector(".dashboard-status .lock-state"), "Ready")
      )

      waitFor(dashboard)
        .until(
          ExpectedConditions.elementToBeClickable(By.cssSelector(".workout-button[aria-label='Start workout']"))
        )
        .click()
      val _ = waitFor(dashboard).until(
        ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".workout-button[aria-label='Stop workout']"))
      )
      waitFor(dashboard)
        .until(
          ExpectedConditions.elementToBeClickable(By.cssSelector(".workout-button[aria-label='Stop workout']"))
        )
        .click()
      val _ = waitFor(dashboard).until(
        ExpectedConditions.visibilityOfElementLocated(By.cssSelector(".workout-button[aria-label='Start workout']"))
      )
    finally
      if dashboard != null then dashboard.quit()
      if counter != null then counter.quit()
