package sgrv.api

import zio.json.{DeriveJsonCodec, JsonCodec, jsonNoExtraFields}

/** Which of the two ways of turning movement into energy an exercise is measured by.
  *
  * They are not two approximations of one thing. Counting reps says every repetition costs the same, which is true of a
  * weight lifted the same way each time and false of a bicycle, where the whole of the effort is in how fast the legs
  * are going round. Counting frequency says the opposite, and the exercise decides which is the honest one.
  */
enum CountsBy:
  /** `Reps x Weight x Factor / 100`. */
  case RepCount

  /** Every rep from the second adds `1 / (its time - the previous rep's time)` to a running sum, and that sum takes the
    * place of the rep count: `Sum x Weight x Factor / 100`. A rep performed twice as fast is worth twice as much.
    */
  case Frequency

object CountsBy:
  given JsonCodec[CountsBy] = DeriveJsonCodec.gen[CountsBy]

/** The unit a weight is entered and shown in. What is stored is always kilograms, so changing this changes the display
  * and nothing else -- a calorie figure that moved by a factor of 2.2 because someone looked at their weight in pounds
  * would be reporting the unit rather than the effort.
  */
enum WeightUnit:
  case Kilograms
  case Pounds

object WeightUnit:
  val PoundsPerKilogram = 2.2046226218

  given JsonCodec[WeightUnit] = DeriveJsonCodec.gen[WeightUnit]

  def show(kilograms: Double, unit: WeightUnit): Double = unit match
    case Kilograms => kilograms
    case Pounds    => kilograms * PoundsPerKilogram

  def toKilograms(entered: Double, unit: WeightUnit): Double = unit match
    case Kilograms => entered
    case Pounds    => entered / PoundsPerKilogram

  def label(unit: WeightUnit): String = unit match
    case Kilograms => "kg"
    case Pounds    => "lb"

/** One thing the account counts: what it is called, what it is done on, and how its effort is measured.
  *
  * The equipment is separate from the name because it is what changes between two otherwise identical exercises, and
  * what the factor is really attached to: "stationary bicycle" costs a different amount of effort on two machines set
  * to two resistances, and the factor is where that lives.
  */
@jsonNoExtraFields
final case class ExerciseType(
    id: String,
    name: String,
    equipment: Option[String] = None,
    countsBy: CountsBy = CountsBy.RepCount,
    /** What a rep, or a unit of cadence, is worth for this exercise, in hundredths. See [[AccountSettings.Divisor]]. */
    factor: Double = AccountSettings.InitialFactor
)

object ExerciseType:
  given JsonCodec[ExerciseType] = DeriveJsonCodec.gen[ExerciseType]

/** Shared settings held on the account's record and read back on every login.
  *
  * Weight and exercise definitions belong to the account, so another tablet can use them. Each dashboard chooses its
  * own exercise from those definitions and can therefore show a different calorie figure from the same reading.
  */
@jsonNoExtraFields
final case class AccountSettings(
    /** Always kilograms. See [[WeightUnit]]. */
    weightKilograms: Double = AccountSettings.InitialWeightKilograms,
    weightUnit: WeightUnit = WeightUnit.Kilograms,
    /** What a new exercise starts at until it is given its own. */
    defaultFactor: Double = AccountSettings.InitialFactor,
    exercises: Seq[ExerciseType] = Seq.empty,
    /** A transient dashboard choice kept in this shape to read older settings JSON and to reuse the calculation helpers
      * below. The backend strips it on reads and writes; each dashboard applies its own choice to a local copy.
      */
    selected: Option[String] = None
):
  /** The account-wide settings, without a dashboard's local choice. */
  def withoutSelection: AccountSettings = copy(selected = None)

  def selectedExercise: Option[ExerciseType] = selected.flatMap(id => exercises.find(_.id == id))

  /** How the chosen exercise is measured, or how an account that has chosen none is. */
  def countsBy: CountsBy = selectedExercise.fold(CountsBy.RepCount)(_.countsBy)

  def factor: Double = selectedExercise.fold(defaultFactor)(_.factor)

object AccountSettings:
  /** The hundred that puts a factor on a scale a person can work with.
    *
    * Without it a calibrated factor is a number like 0.0125: correct, unreadable, impossible to nudge, and three
    * leading zeros away from telling anyone whether one exercise is harder than another. Dividing the formula by a
    * hundred moves every factor into roughly half to two, where 1.25 and 1.30 are visibly different numbers and a step
    * of 0.05 is a real adjustment.
    */
  val Divisor = 100.0

  /** Calibrated against a real machine rather than left at a placeholder.
    *
    * For the frequency formula: a half-hour set at top sustainable effort is about twelve METs, which for a 98 kg
    * exerciser is 648 kcal over 31.5 minutes. A thousand reps at that pace accumulate 529 reciprocal seconds, so the
    * factor is 648 x 100 / (529 x 98).
    *
    * It is a starting point and not a measurement of anyone. The honest way to set it is to run a session, compare this
    * figure with what a heart-rate monitor says, and scale.
    */
  val InitialFactor = 1.25

  /** How far a tap moves a factor. A twentieth, over a range of about half to two: fine enough to calibrate against a
    * heart-rate monitor, coarse enough that the number keeps two decimal places and stays legible.
    */
  val FactorStep = 0.05

  /** A starting weight rather than a claim about anyone. Nothing can be calculated from zero, and an account that has
    * not been through settings yet should still show a figure that moves.
    */
  val InitialWeightKilograms = 70.0

  val Path = "/account/settings"

  val Initial: AccountSettings = AccountSettings()

  given JsonCodec[AccountSettings] = DeriveJsonCodec.gen[AccountSettings]

/** Everything the account holds, and the removing of all of it.
  *
  * One route rather than a sweep the app performs with several: what a person asks for when they ask for this is that
  * nothing of theirs is left, and a client that had to remember every place data is kept would be a client that forgets
  * one the next time somewhere new is written to.
  */
object AccountData:
  val Path = "/account/data"
