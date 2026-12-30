package sgrv.fe

import sgrv.api.{AccountSettings, LiveReading, RepProgress, WorkoutAction, WorkoutControl, WorkoutSnapshot}

/** Builds the completed workout owned by the dashboard whose Stop control was pressed.
  *
  * The selected exercise id is resolved against this dashboard's settings, not against settings held by the counter or
  * by another dashboard. An id whose exercise has since been removed is no longer a selection: the dashboard uses the
  * same generic counting basis as it does when no exercise was chosen, and Stop remains available.
  */
private[fe] object DashboardWorkout:

  /** This dashboard's settings with any exercise that still exists selected. */
  def selectedSettings(settings: AccountSettings, exerciseId: Option[String]): AccountSettings =
    settings.copy(selected = exerciseId.filter(id => settings.exercises.exists(_.id == id)))

  def progress(reading: LiveReading): RepProgress =
    RepProgress(reading.reps, reading.cadenceSum, reading.elapsedSeconds)

  /** The exact Stop request this dashboard will submit to history. */
  def stop(
      reading: LiveReading,
      settings: AccountSettings,
      exerciseId: Option[String]
  ): WorkoutControl =
    val selected = selectedSettings(settings, exerciseId)
    val measured = progress(reading)
    val exerciseType = selected.selectedExercise.map(_.name.trim).filter(_.nonEmpty).getOrElse("Counting")
    val snapshot = WorkoutSnapshot(
      exerciseType = exerciseType,
      calories = Effort.calories(measured.reps, measured.cadenceSum, selected),
      exerciseFactor = selected.factor,
      weightKilograms = selected.weightKilograms,
      countsBy = selected.countsBy
    )
    WorkoutControl(WorkoutAction.Stop, progress = Some(measured), snapshot = Some(snapshot))
