package sgrv.fe

import munit.FunSuite
import sgrv.api.{AccountSettings, ExerciseType}

final class SettingsPanelSuite extends FunSuite:
  test("a completed number preserves the value typed between stepper increments"):
    assertEquals(SettingsPanel.completedNumber("1.23"), Some(1.23))
    assertEquals(SettingsPanel.completedNumber("0.0125"), Some(0.0125))

  test("unfinished or invalid number text does not replace the draft value"):
    assertEquals(SettingsPanel.completedNumber(""), None)
    assertEquals(SettingsPanel.completedNumber("0"), None)
    assertEquals(SettingsPanel.completedNumber("not a number"), None)
    assertEquals(SettingsPanel.completedNumber("NaN"), None)

  test("choosing an exercise locally does not count as a backend settings change"):
    val shared = AccountSettings(exercises = Seq(ExerciseType("cycle", "Stationary bicycle")))

    assert(!SettingsPanel.sharedChanged(shared, shared.copy(selected = Some("cycle"))))
    assert(SettingsPanel.sharedChanged(shared, shared.copy(exercises = Seq.empty)))
