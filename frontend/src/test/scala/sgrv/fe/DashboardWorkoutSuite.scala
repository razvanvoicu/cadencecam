package sgrv.fe

import munit.FunSuite
import sgrv.api.{AccountSettings, CountsBy, ExerciseType, LiveReading, Workout}

class DashboardWorkoutSuite extends FunSuite:

  private val exerciseId = "cycle"

  private def dashboardSettings(factor: Double): AccountSettings =
    AccountSettings(
      weightKilograms = 80.0,
      defaultFactor = 0.5,
      exercises = Seq(ExerciseType(exerciseId, "Stationary bicycle", None, CountsBy.Frequency, factor)),
      selected = Some(exerciseId)
    )

  test("the dashboard where Stop is pressed supplies its factor and calories to history"):
    val reading = LiveReading(
      reps = 100,
      repsPerMinute = 40.0,
      status = "Counting",
      active = true,
      elapsedSeconds = 150.0,
      cadenceSum = 40.0
    )
    val dashboardA = dashboardSettings(1.25)
    val dashboardB = dashboardSettings(1.80)

    val aStop = DashboardWorkout.stop(reading, dashboardA, Some(exerciseId))
    val bStop = DashboardWorkout.stop(reading, dashboardB, Some(exerciseId))
    // Simulates the backend creating the history row from the request made by Dashboard B, where Stop was pressed.
    val historyRecord = Workout(
      id = "w1",
      startedAtMillis = 1_000.0,
      endedAtMillis = Some(2_000.0),
      reps = bStop.progress.get.reps,
      cadenceSum = bStop.progress.get.cadenceSum,
      elapsedSeconds = bStop.progress.get.elapsedSeconds,
      snapshot = bStop.snapshot
    )
    val saved = historyRecord.snapshot.get

    assertEqualsDouble(saved.exerciseFactor, 1.80, 1e-9)
    assertEqualsDouble(saved.calories, 40.0 * 80.0 * 1.80 / 100.0, 1e-9)
    assertNotEquals(saved.exerciseFactor, aStop.snapshot.get.exerciseFactor)
    assertNotEquals(saved.calories, aStop.snapshot.get.calories)
    assertNotEquals(saved.exerciseFactor, dashboardB.defaultFactor)

  test("two dashboards can choose different exercises from the same shared account settings"):
    val shared = AccountSettings(
      weightKilograms = 80.0,
      defaultFactor = 0.5,
      exercises = Seq(
        ExerciseType("cycle", "Stationary bicycle", None, CountsBy.Frequency, 1.25),
        ExerciseType("curl", "Dumbbell curl", None, CountsBy.RepCount, 1.80)
      )
    )
    val reading = LiveReading(100, 40.0, "Counting", active = true, cadenceSum = 40.0)

    val cyclingDashboard = DashboardWorkout.stop(reading, shared, Some("cycle")).snapshot.get
    val curlingDashboard = DashboardWorkout.stop(reading, shared, Some("curl")).snapshot.get

    assertEquals(cyclingDashboard.exerciseType, "Stationary bicycle")
    assertEquals(curlingDashboard.exerciseType, "Dumbbell curl")
    assertNotEquals(cyclingDashboard.calories, curlingDashboard.calories)
    assertEquals(shared.selected, None, "choosing locally must leave the shared settings untouched")

  test("a removed exercise cannot block Stop or produce an unavailable-settings state"):
    val settings = AccountSettings(
      weightKilograms = 80.0,
      defaultFactor = 0.5,
      exercises = Seq(ExerciseType("curl", "Dumbbell curl"))
    )
    val reading = LiveReading(100, 40.0, "Counting", active = true, cadenceSum = 40.0)

    val selected = DashboardWorkout.selectedSettings(settings, Some("deleted"))
    val stop = DashboardWorkout.stop(reading, settings, Some("deleted"))

    assertEquals(selected.selected, None)
    assertEquals(stop.snapshot.get.exerciseType, "Counting")
    assertEqualsDouble(stop.snapshot.get.calories, 100.0 * 80.0 * 0.5 / 100.0, 1e-9)
    assertEquals(stop.progress.map(_.reps), Some(100))
