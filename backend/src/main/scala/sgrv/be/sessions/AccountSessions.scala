package sgrv.be.sessions

import com.google.api.core.{ApiFunction, ApiFutures}
import com.google.cloud.Timestamp
import com.google.cloud.firestore.{DocumentReference, DocumentSnapshot, Firestore, Transaction}
import com.google.common.util.concurrent.MoreExecutors
import java.time.{Duration, Instant}
import scala.jdk.CollectionConverters.*
import sgrv.api.{AccountSettings, CountsBy, RepProgress, Workout, WorkoutSnapshot}
import sgrv.be.store.GoogleFuture
import zio.{Clock, Task, ZIO}
import zio.json.*

/** One account, and the counting sessions it has held.
  *
  * The account document is named by a keyed digest of the email (see [[AccountKey]]), and carries which session is in
  * progress, which browser is counting into it, when that browser last reported, and the account's settings. The
  * sessions themselves are a subcollection and are kept after they close: a finished set is the record worth having --
  * it is what the history lists -- and only the one in progress is live.
  *
  * {{{
  *   CountingSessions/{keyed digest of the email}           activeSession, counter, counterInstance,
  *                                                          counterSeenAt, counterExpiresAt, lastRepAt, settings
  *     events/{auto id}                                     Login or Logout, authentication session, timestamp
  *     peerSignals/{auto id}                                one step of a peer exchange
  *     peerDiagnostics/{auto id}                            what a client reported about a pairing attempt
  *     sessions/{session id}                                startedAt, completedAt, endedBy, counter,
  *                                                          reps, repsAt, cadenceSum, elapsedSeconds
  *       traces/{trace id}                                  one captured recording (see TraceSchema)
  * }}}
  */
private[sessions] object AccountSchema:
  val collection = "CountingSessions"
  val sessions = "sessions"
  val events = "events"

  /** Recordings belong to the workout that produced them. Peer messages live at account level because the dashboard
    * must reach the counter before Start has created a workout.
    */
  val traces = "traces"
  val peerSignals = "peerSignals"

  /** What a client says about how a pairing is going, kept apart from the exchange it describes.
    *
    * One is filed on every ICE, gathering and connection change, so they outnumber the offers, answers and candidates
    * several times over. Sharing a collection with the exchange is what stopped devices pairing: a reader takes the
    * mailbox in order, a page at a time, and a drift of diagnostics can fill that page entirely -- leaving the offer it
    * was waiting for beyond the end of it, where it is never reached. Nothing reads these as part of an exchange; they
    * are kept so a pairing that failed can be read afterwards.
    */
  val peerDiagnostics = "peerDiagnostics"

  /** The old per-workout mailbox, retained only so deleting an older workout removes everything beneath it. */
  val signals = "signals"

  /** The session in progress, absent when the account has none. One field, so "one active session per account" is a
    * property of the shape rather than something that has to be enforced by a query.
    */
  val activeSession = "activeSession"

  /** When the counting device last reported, which is what the idle timeout reads.
    *
    * Named for the rep it was meant to date, but moved by every accepted report, and a counter reports every ten
    * seconds whether or not a rep has been counted since. So what closes a session for being idle is a counter that has
    * stopped reporting -- its page closed, its phone asleep -- rather than an exerciser resting in front of one.
    */
  val lastRepAt = "lastRepAt"
  val startedAt = "startedAt"
  val completedAt = "completedAt"

  /** Why a session ended: the operator stopped it, it went quiet, or another device took the role. */
  val endedBy = "endedBy"

  /** Which browser session is counting, so a takeover is a change of hand rather than a new session. */
  val counter = "counter"

  /** Which durable app installation took the counter role.
    *
    * Unlike `counter`, this survives a new authentication session. It is used only to avoid asking an installation to
    * take over from itself; the session-derived `counter` remains the credential checked on every write.
    */
  val counterInstance = "counterInstance"

  /** The Counter role is a renewable lease rather than a permanent marker. The foreground Counter refreshes its
    * activity mark through ownership checks, while the authentication expiry puts an absolute ceiling on the lease.
    */
  val counterSeenAt = "counterSeenAt"
  val counterExpiresAt = "counterExpiresAt"

  /** What a workout measured, plus the dashboard conclusion frozen for a completed history row. */
  val reps = "reps"
  val repsAt = "repsAt"
  val cadenceSum = "cadenceSum"
  val elapsedSeconds = "elapsedSeconds"
  val exerciseType = "exerciseType"
  val calories = "calories"
  val exerciseFactor = "exerciseFactor"
  val weightKilograms = "weightKilograms"
  val countsBy = "countsBy"

  /** Authentication activity is an event stream, not a workout. The session value is a one-way digest of the
    * application credential, useful for telling devices apart without copying the credential into another collection.
    */
  val eventType = "type"
  val eventAt = "at"
  val authenticationSession = "authenticationSession"

  /** What the account has set, as the JSON the two ends already agree on.
    *
    * One string rather than a nest of fields, for the reason the traces are: nothing is ever queried by a weight or a
    * factor, and a document that named each of them would have every exercise's every field indexed for the benefit of
    * no reader at all.
    */
  val settings = "settings"

private[sessions] enum SessionEnd:
  case Stopped, Idle, TakenOver, LoggedOut

private[sessions] enum AuthenticationEventType:
  case Login, Logout

private[sessions] object AccountSessions:
  val idleVariable = "COUNTING_IDLE_MINUTES"

  /** How long a session may go without a report before it is closed. Ten minutes: long enough to set up between suites
    * and to argue with a camera, short enough that a session left open overnight is not still open in the morning.
    */
  val defaultIdle: Duration = Duration.ofMinutes(10)

  /** Whether a session has gone quiet for longer than it is allowed to, judged by the mark [[AccountSchema.lastRepAt]]
    * holds. A session that has never been marked has only just opened, and is not closed for it.
    */
  def goneQuiet(lastRepAt: Option[Instant], now: Instant, idleAfter: Duration): Boolean =
    lastRepAt.exists(quiet => quiet.isBefore(now.minus(idleAfter)))

  /** Whether a persisted Counter owner can no longer represent an open client session.
    *
    * A pre-lease idle marker has no activity or authentication timestamp and is stale immediately. An older active
    * workout can use its last report as the migration heartbeat, so deploying this change does not interrupt a Counter
    * which is actually still reporting.
    */
  def counterExpired(
      counter: Option[String],
      counterSeenAt: Option[Instant],
      counterExpiresAt: Option[Instant],
      lastRepAt: Option[Instant],
      now: Instant,
      idleAfter: Duration
  ): Boolean =
    counter.exists: _ =>
      val lastActivity = counterSeenAt.orElse(lastRepAt)
      counterExpiresAt.exists(expiry => !now.isBefore(expiry)) ||
      lastActivity.forall(activity => activity.isBefore(now.minus(idleAfter)))

  /** How far back a peer exchange is worth reading. A link forms in seconds, so an older offer belongs to an attempt
    * both ends have given up on, and answering one is worse than not answering.
    */
  val peerWindow: Duration = Duration.ofSeconds(120)

  /** How many messages one read hands back. Enough for several whole exchanges: an offer, an answer and a handful of
    * candidates each.
    */
  val peerPage = 64

  /** Where a read starts: where the caller left off, but never further back than the window.
    *
    * The clamp is what stops a reader being stranded. A cursor only moves when there is something to move it past, so
    * one that falls behind the window would otherwise stay there for as long as the client ran, reading the same stale
    * page while every fresh offer piled up beyond its end.
    */
  private[sessions] def readFloor(since: Option[Instant], now: Instant): Instant =
    val oldest = now.minus(peerWindow)
    since.filter(_.isAfter(oldest)).getOrElse(oldest)

  /** Where the next read should start, given the page this one read.
    *
    * Past whatever is being handed over, and no further: taking the newest of everything would advance past the other
    * end's answer whenever the two were written in the same instant, and that answer would then never be handed on.
    *
    * A page which is full and holds nothing from the other end is the exception. Everything in it was filed by the
    * caller, so there is nothing in it left to hand over, and leaving the cursor where it is would mean reading that
    * same page for ever. Only a full page qualifies: a short one may still be growing, and the message that completes
    * it may land in the instant the cursor would otherwise skip.
    */
  private[sessions] def nextCursor(
      page: Seq[(String, Instant)],
      mine: String,
      floor: Instant
  ): Instant =
    val theirs = page.collect { case (from, at) if from != mine => at }
    theirs.maxOption
      .orElse(Option.when(page.sizeIs >= peerPage)(page.map(_._2).max))
      .getOrElse(floor)

  /** Firestore keeps the fractional part of a timestamp. `toDate` loses everything below a millisecond, putting the
    * cursor before a signal already handed over and making that signal appear again on every poll.
    */
  private[sessions] def signalInstant(at: Timestamp): Instant =
    Instant.ofEpochSecond(at.getSeconds, at.getNanos.toLong)

  /** The account's store, with the configured timeout. */
  def store(firestore: Firestore): ZIO[Any, Nothing, AccountSessionStore] =
    idleAfter.map(AccountSessionStore(firestore, _))

  /** The account document's name and the session in progress, or nothing when neither is available.
    *
    * One place where "which session am I writing to" is answered, so no route has to work it out from a cookie: the
    * session belongs to the account, and the account is whoever is signed in.
    */
  def active(firestore: Firestore, email: String): ZIO[Any, Throwable, Option[(String, String)]] =
    accountState(firestore, email).map(_.flatMap((name, state) => state.active.map(name -> _)))

  /** The account record after applying the idle timeout, paired with its opaque document name. */
  def accountState(
      firestore: Firestore,
      email: String,
      caller: Option[CounterLease] = None
  ): ZIO[Any, Throwable, Option[(String, AccountState)]] =
    AccountKey
      .of(email)
      .flatMap:
        case None       => ZIO.none
        case Some(name) =>
          for
            keeper <- store(firestore)
            now <- Clock.instant
            state <- keeper.state(name, now, caller)
          yield Some(name -> state)

  /** The configured timeout, or the default when it is unset or unreadable. */
  def idleAfter: ZIO[Any, Nothing, Duration] =
    zio.System
      .env(idleVariable)
      .catchAll(_ => ZIO.succeed(None))
      .map: configured =>
        configured
          .flatMap(value => scala.util.Try(value.trim.toLong).toOption)
          .filter(_ > 0)
          .fold(defaultIdle)(Duration.ofMinutes)

/** What a device is told when it arrives: whether this account already has something counting. */
private[sessions] final case class AccountState(
    active: Option[String],
    counter: Option[String],
    counterInstance: Option[String]
)

/** The atomic result of filing a counter's raw progress. Keeping the two refusals distinct lets an in-flight report
  * learn that a dashboard has already stopped this workout without mistaking that ordinary close for a takeover.
  */
private[sessions] enum ProgressWrite:
  case Recorded(session: String)
  case NotActive
  case Displaced

private[sessions] final case class CounterLease(session: String, expiresAt: Option[Instant])

private[sessions] object AccountSessionStore:
  /** Firestore caps a batch at five hundred; this leaves room and keeps one commit small. */
  val DeleteBatch = 400

  /** One stored session, as the history lists it. Absent fields read as a workout that counted nothing, which is what a
    * session opened and abandoned without a rep actually is.
    */
  private[sessions] def workoutOf(document: com.google.cloud.firestore.DocumentSnapshot): Workout =
    def millis(field: String) = Option(document.getTimestamp(field)).map(_.toDate.toInstant.toEpochMilli.toDouble)
    val snapshot =
      for
        exerciseType <- Option(document.getString(AccountSchema.exerciseType))
        calories <- Option(document.getDouble(AccountSchema.calories)).map(_.doubleValue)
        exerciseFactor <- Option(document.getDouble(AccountSchema.exerciseFactor)).map(_.doubleValue)
        weightKilograms <- Option(document.getDouble(AccountSchema.weightKilograms)).map(_.doubleValue)
        countsBy <- Option(document.getString(AccountSchema.countsBy))
          .flatMap(value => scala.util.Try(CountsBy.valueOf(value)).toOption)
      yield WorkoutSnapshot(exerciseType, calories, exerciseFactor, weightKilograms, countsBy)
    Workout(
      id = document.getId,
      startedAtMillis = millis(AccountSchema.startedAt).getOrElse(0.0),
      endedAtMillis = millis(AccountSchema.completedAt),
      reps = Option(document.getLong(AccountSchema.reps)).fold(0)(_.intValue),
      cadenceSum = Option(document.getDouble(AccountSchema.cadenceSum)).fold(0.0)(_.doubleValue),
      elapsedSeconds = Option(document.getDouble(AccountSchema.elapsedSeconds)).fold(0.0)(_.doubleValue),
      endedBy = Option(document.getString(AccountSchema.endedBy)),
      snapshot = snapshot
    )

private[sessions] final class AccountSessionStore(firestore: Firestore, idleAfter: Duration):

  private def account(name: String): DocumentReference =
    firestore.collection(AccountSchema.collection).document(name)

  private def stamp(at: Instant) = Timestamp.ofTimeSecondsAndNanos(at.getEpochSecond, at.getNano)

  /** Reads an account and decides all writes which depend on it inside one Firestore transaction. Firestore may invoke
    * the callback more than once when another request changes the account concurrently, so callers must derive their
    * answer only from the supplied snapshot and limit their effects to writes on `transaction`.
    */
  private def transact[A](name: String)(
      decide: (Transaction, DocumentReference, DocumentSnapshot) => A
  ): Task[A] =
    val reference = account(name)
    GoogleFuture.fromApiFuture:
      firestore.runAsyncTransaction[A]: transaction =>
        ApiFutures.transform(
          transaction.get(reference),
          new ApiFunction[DocumentSnapshot, A]:
            override def apply(snapshot: DocumentSnapshot): A = decide(transaction, reference, snapshot)
          ,
          MoreExecutors.directExecutor()
        )

  private def stateOf(snapshot: DocumentSnapshot): AccountState =
    if !snapshot.exists then AccountState(None, None, None)
    else
      AccountState(
        Option(snapshot.getString(AccountSchema.activeSession)),
        Option(snapshot.getString(AccountSchema.counter)),
        Option(snapshot.getString(AccountSchema.counterInstance))
      )

  private def quietSince(snapshot: DocumentSnapshot): Option[Instant] =
    Option(snapshot.getTimestamp(AccountSchema.lastRepAt)).map(_.toDate.toInstant)

  private def counterSeenAt(snapshot: DocumentSnapshot): Option[Instant] =
    Option(snapshot.getTimestamp(AccountSchema.counterSeenAt)).map(_.toDate.toInstant)

  private def counterExpiresAt(snapshot: DocumentSnapshot): Option[Instant] =
    Option(snapshot.getTimestamp(AccountSchema.counterExpiresAt)).map(_.toDate.toInstant)

  private def end(
      transaction: Transaction,
      reference: DocumentReference,
      session: String,
      why: SessionEnd,
      now: Instant,
      clearCounter: Boolean
  ): Unit =
    val ended = Map[String, AnyRef](
      AccountSchema.completedAt -> stamp(now),
      AccountSchema.endedBy -> why.toString
    )
    val _ = transaction.set(
      reference.collection(AccountSchema.sessions).document(session),
      ended.asJava,
      com.google.cloud.firestore.SetOptions.merge()
    )
    val cleared = Map.newBuilder[String, AnyRef]
    cleared += (AccountSchema.activeSession -> com.google.cloud.firestore.FieldValue.delete())
    cleared += (AccountSchema.lastRepAt -> com.google.cloud.firestore.FieldValue.delete())
    if clearCounter then
      cleared += (AccountSchema.counter -> com.google.cloud.firestore.FieldValue.delete())
      cleared += (AccountSchema.counterInstance -> com.google.cloud.firestore.FieldValue.delete())
      cleared += (AccountSchema.counterSeenAt -> com.google.cloud.firestore.FieldValue.delete())
      cleared += (AccountSchema.counterExpiresAt -> com.google.cloud.firestore.FieldValue.delete())
    val _ = transaction.update(reference, cleared.result().asJava)

  private def clearCounter(transaction: Transaction, reference: DocumentReference): Unit =
    val _ = transaction.update(
      reference,
      Map[String, AnyRef](
        AccountSchema.counter -> com.google.cloud.firestore.FieldValue.delete(),
        AccountSchema.counterInstance -> com.google.cloud.firestore.FieldValue.delete(),
        AccountSchema.counterSeenAt -> com.google.cloud.firestore.FieldValue.delete(),
        AccountSchema.counterExpiresAt -> com.google.cloud.firestore.FieldValue.delete()
      ).asJava
    )

  /** Applies both workout inactivity and Counter-lease expiry before a request is allowed to observe or mutate the
    * account. Expiry closes an active workout as Idle and always removes ownership, so a later login cannot be asked to
    * take over from a client session which no longer exists.
    */
  private def current(
      transaction: Transaction,
      reference: DocumentReference,
      snapshot: DocumentSnapshot,
      now: Instant
  ): AccountState =
    val found = stateOf(snapshot)
    val workoutExpired = found.active.exists(_ => AccountSessions.goneQuiet(quietSince(snapshot), now, idleAfter))
    val leaseExpired = AccountSessions.counterExpired(
      found.counter,
      counterSeenAt(snapshot),
      counterExpiresAt(snapshot),
      quietSince(snapshot),
      now,
      idleAfter
    )
    if workoutExpired || leaseExpired then
      found.active match
        case Some(session) => end(transaction, reference, session, SessionEnd.Idle, now, clearCounter = true)
        case None          => clearCounter(transaction, reference)
      AccountState(None, None, None)
    else found

  /** What is counting for this account, closing a session first if it has gone quiet for longer than the timeout.
    *
    * Evaluated when someone asks rather than swept by a timer: an idle instance runs no code, so a background job would
    * need scheduling, while every question that matters arrives as a request anyway.
    */
  def state(name: String, now: Instant, caller: Option[CounterLease] = None): Task[AccountState] =
    transact(name): (transaction, reference, snapshot) =>
      val found = current(transaction, reference, snapshot, now)
      caller
        .filter(lease => found.counter.contains(lease.session))
        .foreach: lease =>
          val heartbeat = Map.newBuilder[String, AnyRef]
          heartbeat += (AccountSchema.counterSeenAt -> stamp(now))
          lease.expiresAt.foreach(expiry => heartbeat += (AccountSchema.counterExpiresAt -> stamp(expiry)))
          val _ = transaction.set(reference, heartbeat.result().asJava, com.google.cloud.firestore.SetOptions.merge())
      found

  /** Takes the counter's role without starting a workout. If a workout is already active this is a takeover within it,
    * preserving the run while ensuring that only the new browser may report or stop it.
    */
  def takeCounter(
      name: String,
      browserSession: String,
      instanceId: Option[String],
      sessionExpiresAt: Option[Instant],
      now: Instant
  ): Task[AccountState] =
    transact(name): (transaction, reference, snapshot) =>
      val before = current(transaction, reference, snapshot, now)
      val active = before.active
      val moved = Map[String, AnyRef](
        AccountSchema.counter -> browserSession,
        AccountSchema.counterInstance -> instanceId.fold[AnyRef](
          com.google.cloud.firestore.FieldValue.delete()
        )(identity),
        AccountSchema.counterSeenAt -> stamp(now),
        AccountSchema.counterExpiresAt -> sessionExpiresAt.fold[AnyRef](
          com.google.cloud.firestore.FieldValue.delete()
        )(stamp)
      )
      val _ = transaction.set(reference, moved.asJava, com.google.cloud.firestore.SetOptions.merge())
      active.foreach: session =>
        val _ = transaction.set(
          reference.collection(AccountSchema.sessions).document(session),
          moved.asJava,
          com.google.cloud.firestore.SetOptions.merge()
        )
      AccountState(active, Some(browserSession), instanceId)

  /** Opens a workout for the browser currently holding the counter role. Repeated Start requests are idempotent. */
  def startWorkout(
      name: String,
      browserSession: String,
      now: Instant
  ): Task[Option[String]] =
    // Chosen outside the callback because Firestore may retry a transaction. Every attempt must create the same
    // session rather than leaving the caller with whichever random id the final attempt happened to choose.
    val newSession = f"${now.toEpochMilli}%d-${scala.util.Random.nextInt(0x1000)}%03x"
    transact(name): (transaction, reference, snapshot) =>
      val found = current(transaction, reference, snapshot, now)
      Option.when(found.counter.contains(browserSession)):
        found.active match
          case Some(session) => session
          case None          =>
            val opened = Map[String, AnyRef](
              AccountSchema.startedAt -> stamp(now),
              AccountSchema.counter -> browserSession
            )
            val _ = transaction.create(
              reference.collection(AccountSchema.sessions).document(newSession),
              opened.asJava
            )
            val _ = transaction.set(
              reference,
              Map[String, AnyRef](
                AccountSchema.activeSession -> newSession,
                AccountSchema.lastRepAt -> stamp(now),
                AccountSchema.counterSeenAt -> stamp(now)
              ).asJava,
              com.google.cloud.firestore.SetOptions.merge()
            )
            newSession

  private def progressFields(progress: RepProgress, now: Instant): Map[String, AnyRef] =
    Map[String, AnyRef](
      AccountSchema.reps -> java.lang.Long.valueOf(progress.reps.toLong),
      AccountSchema.repsAt -> stamp(now),
      AccountSchema.cadenceSum -> java.lang.Double.valueOf(progress.cadenceSum),
      AccountSchema.elapsedSeconds -> java.lang.Double.valueOf(progress.elapsedSeconds)
    )

  private def snapshotFields(snapshot: WorkoutSnapshot): Map[String, AnyRef] =
    Map[String, AnyRef](
      AccountSchema.exerciseType -> snapshot.exerciseType,
      AccountSchema.calories -> java.lang.Double.valueOf(snapshot.calories),
      AccountSchema.exerciseFactor -> java.lang.Double.valueOf(snapshot.exerciseFactor),
      AccountSchema.weightKilograms -> java.lang.Double.valueOf(snapshot.weightKilograms),
      AccountSchema.countsBy -> snapshot.countsBy.toString
    )

  /** Closes from the counter's own control, with raw measurement only. */
  def stopWorkoutFromCounter(
      name: String,
      browserSession: String,
      progress: RepProgress,
      now: Instant
  ): Task[Option[String]] =
    stopWorkout(name, Some(browserSession), progress, None, now)

  /** Closes from a dashboard and stores exactly the snapshot calculated by that dashboard. */
  def stopWorkoutFromDashboard(
      name: String,
      progress: RepProgress,
      workoutSnapshot: WorkoutSnapshot,
      now: Instant
  ): Task[Option[String]] =
    stopWorkout(name, None, progress, Some(workoutSnapshot), now)

  /** Writes the final measurement and closes the active workout in the same transaction. The counter role remains so
    * either screen can start the next workout without re-entering or re-pairing.
    */
  private def stopWorkout(
      name: String,
      requiredCounter: Option[String],
      progress: RepProgress,
      workoutSnapshot: Option[WorkoutSnapshot],
      now: Instant
  ): Task[Option[String]] =
    transact(name): (transaction, reference, snapshot) =>
      val found = current(transaction, reference, snapshot, now)
      found.active
        .filter(_ => requiredCounter.forall(found.counter.contains))
        .map: session =>
          val completed =
            progressFields(progress, now) ++ workoutSnapshot.fold(Map.empty[String, AnyRef])(snapshotFields)
          val _ = transaction.set(
            reference.collection(AccountSchema.sessions).document(session),
            completed.asJava,
            com.google.cloud.firestore.SetOptions.merge()
          )
          end(transaction, reference, session, SessionEnd.Stopped, now, clearCounter = false)
          val _ = transaction.set(
            reference,
            Map[String, AnyRef](AccountSchema.counterSeenAt -> stamp(now)).asJava,
            com.google.cloud.firestore.SetOptions.merge()
          )
          session

  /** Records what a workout has measured so far. Also moves the account's idle mark, whatever the count: see
    * [[AccountSchema.lastRepAt]].
    */
  def counted(
      name: String,
      browserSession: String,
      progress: RepProgress,
      now: Instant
  ): Task[ProgressWrite] =
    transact(name): (transaction, reference, snapshot) =>
      val found = current(transaction, reference, snapshot, now)
      found.active match
        case None                                               => ProgressWrite.NotActive
        case Some(_) if !found.counter.contains(browserSession) => ProgressWrite.Displaced
        case Some(session)                                      =>
          val _ = transaction.set(
            reference.collection(AccountSchema.sessions).document(session),
            progressFields(progress, now).asJava,
            com.google.cloud.firestore.SetOptions.merge()
          )
          val _ = transaction.set(
            reference,
            Map[String, AnyRef](
              AccountSchema.lastRepAt -> stamp(now),
              AccountSchema.counterSeenAt -> stamp(now)
            ).asJava,
            com.google.cloud.firestore.SetOptions.merge()
          )
          ProgressWrite.Recorded(session)

  /** What the account has set, or nothing when it has never said.
    *
    * Unreadable settings are treated as absent rather than as a failure: the shape can only have changed because this
    * app changed it, and refusing to open a dashboard over a field it no longer understands would be a worse outcome
    * than starting again from the defaults.
    */
  def settings(name: String): Task[Option[AccountSettings]] =
    GoogleFuture
      .fromApiFuture(account(name).get())
      .flatMap: snapshot =>
        Option
          .when(snapshot.exists)(Option(snapshot.getString(AccountSchema.settings)))
          .flatten
          .fold(ZIO.none): stored =>
            stored.fromJson[AccountSettings] match
              case Right(settings) => ZIO.some(settings.withoutSelection)
              case Left(details)   =>
                ZIO.logWarning(s"Ignoring unreadable account settings: $details").as(None)

  def saveSettings(name: String, settings: AccountSettings): Task[Unit] =
    GoogleFuture
      .fromApiFuture(
        account(name).set(
          Map[String, AnyRef](AccountSchema.settings -> settings.withoutSelection.toJson).asJava,
          com.google.cloud.firestore.SetOptions.merge()
        )
      )
      .unit

  /** The account's workouts, newest first.
    *
    * Read straight from the sessions subcollection rather than from a query across accounts: an account's own sessions
    * are its own subcollection, so this needs no index and can see nobody else's.
    */
  def history(name: String, limit: Int): Task[Seq[Workout]] =
    val query = account(name)
      .collection(AccountSchema.sessions)
      .orderBy(AccountSchema.startedAt, com.google.cloud.firestore.Query.Direction.DESCENDING)
      .limit(limit)
    GoogleFuture
      .fromApiFuture(query.get())
      .map(_.getDocuments.asScala.toSeq.map(AccountSessionStore.workoutOf))

  /** Throws one workout away, with everything filed under it.
    *
    * The recordings and the pairing messages go with it: they belong to that workout and to nothing else, and a
    * deletion that left them behind would be a deletion in name only. Firestore does not remove a document's
    * subcollections when the document goes, so they are removed first and by hand.
    */
  def discard(name: String, session: String): Task[Unit] =
    val workout = account(name).collection(AccountSchema.sessions).document(session)
    for
      _ <- forget(workout)
      // If the account was counting into it, it no longer is: a pointer to a workout that has gone would leave the
      // next device believing something was already counting and refusing to start.
      snapshot <- GoogleFuture.fromApiFuture(account(name).get())
      counting = Option.when(snapshot.exists)(Option(snapshot.getString(AccountSchema.activeSession))).flatten
      _ <- ZIO
        .when(counting.contains(session)):
          GoogleFuture.fromApiFuture(
            account(name).update(
              Map[String, AnyRef](
                AccountSchema.activeSession -> com.google.cloud.firestore.FieldValue.delete(),
                AccountSchema.lastRepAt -> com.google.cloud.firestore.FieldValue.delete()
              ).asJava
            )
          )
        .unit
    yield ()

  /** Removes one workout with everything filed under it. Firestore leaves a document's subcollections behind when the
    * document goes, so they are emptied first and by hand.
    */
  private def forget(workout: com.google.cloud.firestore.DocumentReference): Task[Unit] =
    ZIO.foreachDiscard(Seq(AccountSchema.traces, AccountSchema.signals))(under =>
      deleteAll(workout.collection(under))
    ) *>
      GoogleFuture.fromApiFuture(workout.delete()).unit

  /** Everything this account has: its workouts, its settings, and the test results filed under its address.
    *
    * The account document goes last. It holds the pointer to whatever was counting, so while it stands the app still
    * behaves as though there were a session; removing it first and then failing halfway would leave the workouts
    * orphaned under a name nothing refers to any more.
    */
  def forgetEverything(name: String, email: String): Task[Unit] =
    val sessions = account(name).collection(AccountSchema.sessions)
    def nextPage: Task[Unit] =
      GoogleFuture
        .fromApiFuture(sessions.limit(AccountSessionStore.DeleteBatch).get())
        .flatMap: found =>
          val documents = found.getDocuments.asScala.toSeq
          if documents.isEmpty then ZIO.unit
          else ZIO.foreachDiscard(documents)(document => forget(document.getReference)) *> nextPage
    for
      _ <- nextPage
      _ <- deleteAll(account(name).collection(AccountSchema.peerSignals))
      _ <- deleteAll(account(name).collection(AccountSchema.peerDiagnostics))
      _ <- deleteAll(account(name).collection(AccountSchema.events))
      _ <- GoogleFuture.fromApiFuture(account(name).delete())
      _ <- deleteAll(
        firestore
          .collection(TestEventSchema.collection)
          .whereEqualTo(TestEventSchema.userEmail, email)
      )
    yield ()

  /** Records authentication activity beside the account, but outside its workout collection. A login can therefore
    * never appear in history or make the account look as though a workout is running.
    */
  def recordAuthenticationEvent(
      name: String,
      eventType: AuthenticationEventType,
      authenticationSession: String,
      at: Instant
  ): Task[Unit] =
    val fields = Map[String, AnyRef](
      AccountSchema.eventType -> eventType.toString,
      AccountSchema.eventAt -> stamp(at),
      AccountSchema.authenticationSession -> authenticationSession
    )
    GoogleFuture
      .fromApiFuture(account(name).collection(AccountSchema.events).document().create(fields.asJava))
      .unit

  /** Empties a query's results, in batches, because Firestore has no recursive delete from a client library. */
  private def deleteAll(collection: com.google.cloud.firestore.Query): Task[Unit] =
    GoogleFuture
      .fromApiFuture(collection.limit(AccountSessionStore.DeleteBatch).get())
      .flatMap: found =>
        val documents = found.getDocuments.asScala.toSeq
        if documents.isEmpty then ZIO.unit
        else
          val batch = firestore.batch()
          documents.foreach(document => { val _ = batch.delete(document.getReference) })
          GoogleFuture.fromApiFuture(batch.commit()) *> deleteAll(collection)

  /** Files a captured recording under the session that produced it. */
  def recordTrace(name: String, session: String, traceId: String, fields: Map[String, AnyRef]): Task[Unit] =
    GoogleFuture
      .fromApiFuture(
        account(name)
          .collection(AccountSchema.sessions)
          .document(session)
          .collection(AccountSchema.traces)
          .document(traceId)
          .create(fields.asJava)
      )
      .unit

  /** Files one step of a peer exchange under the account. Pairing has to precede Start so a dashboard can ask the
    * counter to create the workout; the two-minute read window keeps abandoned exchanges from being reused.
    */
  def postSignal(
      name: String,
      from: String,
      kind: String,
      body: String,
      peer: String,
      at: Instant
  ): Task[Unit] = post(name, AccountSchema.peerSignals, from, kind, body, peer, at)

  /** Files what a client reported about a pairing, which no exchange ever reads. See [[AccountSchema.peerDiagnostics]].
    */
  def postDiagnostic(
      name: String,
      from: String,
      kind: String,
      body: String,
      peer: String,
      at: Instant
  ): Task[Unit] = post(name, AccountSchema.peerDiagnostics, from, kind, body, peer, at)

  private def post(
      name: String,
      collection: String,
      from: String,
      kind: String,
      body: String,
      peer: String,
      at: Instant
  ): Task[Unit] =
    val fields = Map[String, AnyRef](
      "postedAt" -> stamp(at),
      "from" -> from,
      "kind" -> kind,
      "body" -> body,
      // Which watching device this belongs to. A counter may be watched by several at once, and an offer, an answer
      // and a set of candidates belong to one pair of ends rather than to the account.
      "peer" -> peer
    )
    GoogleFuture
      .fromApiFuture(
        account(name)
          .collection(collection)
          .document()
          .create(fields.asJava)
      )
      .unit

  /** Throws away exchange messages too old for any reader to want.
    *
    * The mailbox is account-level, because a dashboard has to reach the counter before a workout exists to file it
    * under; nothing else removes from it, so without this it grows for the life of the account. Called when a fresh
    * offer arrives, which is both the moment a new attempt begins and the moment everything before the window is
    * certainly dead.
    */
  def prunePeerSignals(name: String, now: Instant): Task[Unit] =
    deleteAll(
      account(name)
        .collection(AccountSchema.peerSignals)
        .whereLessThan("postedAt", stamp(now.minus(AccountSessions.peerWindow)))
    )

  /** Everything the other end has filed since the cursor, oldest first, with the position to ask from next time.
    *
    * The window and the cursor are [[AccountSessions.readFloor]] and [[AccountSessions.nextCursor]], which are where
    * the rules about what a reader may miss are stated and tested.
    */
  def signalsFor(
      name: String,
      mine: String,
      since: Option[Instant],
      now: Instant
  ): Task[(Seq[(String, String, String)], String)] =
    val floor = AccountSessions.readFloor(since, now)
    val query = account(name)
      .collection(AccountSchema.peerSignals)
      .whereGreaterThan("postedAt", stamp(floor))
      .orderBy("postedAt", com.google.cloud.firestore.Query.Direction.ASCENDING)
      .limit(AccountSessions.peerPage)
    GoogleFuture
      .fromApiFuture(query.get())
      .map: found =>
        val documents = found.getDocuments.asScala.toSeq
        val theirs = documents.filter(document => document.getString("from") != mine).map { document =>
          (
            Option(document.getString("kind")).getOrElse(""),
            Option(document.getString("body")).getOrElse(""),
            Option(document.getString("peer")).getOrElse("")
          )
        }
        val page = documents.flatMap: document =>
          Option(document.getTimestamp("postedAt"))
            .map(at => Option(document.getString("from")).getOrElse("") -> AccountSessions.signalInstant(at))
        (theirs, AccountSessions.nextCursor(page, mine, floor).toString)

  /** Ends whichever session is active and leaves it as a record. The decision and both document changes are one
    * transaction, so a concurrent takeover cannot leave the account pointing at a completed session or clear a newer
    * one. A session already quiet is still recorded as idle rather than as the later event which happened to notice it.
    */
  def close(name: String, why: SessionEnd, now: Instant): Task[Option[String]] =
    transact(name): (transaction, reference, snapshot) =>
      val current = stateOf(snapshot)
      current.active match
        case Some(session) =>
          val actual =
            if AccountSessions.goneQuiet(quietSince(snapshot), now, idleAfter) then SessionEnd.Idle else why
          end(transaction, reference, session, actual, now, clearCounter = true)
          Some(session)
        case None if current.counter.isDefined =>
          val _ = transaction.update(
            reference,
            Map[String, AnyRef](
              AccountSchema.counter -> com.google.cloud.firestore.FieldValue.delete(),
              AccountSchema.counterInstance -> com.google.cloud.firestore.FieldValue.delete(),
              AccountSchema.counterSeenAt -> com.google.cloud.firestore.FieldValue.delete(),
              AccountSchema.counterExpiresAt -> com.google.cloud.firestore.FieldValue.delete(),
              AccountSchema.lastRepAt -> com.google.cloud.firestore.FieldValue.delete()
            ).asJava
          )
          None
        case None => None

  /** Releases this device only when it still owns the counter role, closing its workout at the same time.
    *
    * A dashboard logging out must not stop another device's workout. Conversely, invalidating the credential of the
    * actual counter without closing its workout would leave an owner which can never report again.
    */
  def closeForCounter(
      name: String,
      browserSession: String,
      why: SessionEnd,
      now: Instant
  ): Task[Option[String]] =
    transact(name): (transaction, reference, snapshot) =>
      val current = stateOf(snapshot)
      if !current.counter.contains(browserSession) then None
      else
        current.active match
          case Some(session) =>
            val actual =
              if AccountSessions.goneQuiet(quietSince(snapshot), now, idleAfter) then SessionEnd.Idle else why
            end(transaction, reference, session, actual, now, clearCounter = true)
            Some(session)
          case None =>
            val _ = transaction.update(
              reference,
              Map[String, AnyRef](
                AccountSchema.counter -> com.google.cloud.firestore.FieldValue.delete(),
                AccountSchema.counterInstance -> com.google.cloud.firestore.FieldValue.delete(),
                AccountSchema.counterSeenAt -> com.google.cloud.firestore.FieldValue.delete(),
                AccountSchema.counterExpiresAt -> com.google.cloud.firestore.FieldValue.delete(),
                AccountSchema.lastRepAt -> com.google.cloud.firestore.FieldValue.delete()
              ).asJava
            )
            None
