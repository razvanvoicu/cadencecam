package sgrv.be.sessions

import com.google.cloud.firestore.Firestore
import java.time.Instant
import sgrv.api.{PeerRole, PeerSignal, PeerSignals}
import sgrv.be.BackendCapabilities
import sgrv.be.auth.SessionStore
import sgrv.be.core.{AccessPolicy, BackendPlugin, CapabilitySet, RequestContext}
import zio.{Cause, Clock, ZIO}
import zio.http.{Header, Method, Request, Response, Routes, Status, handler}
import zio.json.*

/** The post box two browsers use to find each other before talking directly.
  *
  * Everything here is filed under the account, which both devices resolve from being signed in -- so neither needs to
  * know anything about the other, and neither needs to land in the same server process. It cannot be filed under a
  * workout: the link is how a dashboard asks the counter to start the first one.
  *
  * Nothing here reads what it carries. An offer, an answer and a handful of candidates are opaque strings as the
  * browser produced them, filed and handed to the other end.
  */
object PeerSignalling extends BackendPlugin:
  type Requires = Firestore & SessionStore

  override val id = "peer-signalling"
  override val requirements: CapabilitySet[Requires] =
    CapabilitySet.one(BackendCapabilities.firestore) ++ CapabilitySet.one(BackendCapabilities.sessionStore)
  override val accessPolicy: AccessPolicy[Requires] = AccessPolicy.Authenticated
  override val routes: Routes[Requires & RequestContext, Nothing] =
    Routes(
      Method.POST / "live" / "signal" -> handler((request: Request) => post(request)),
      Method.GET / "live" / "signal" -> handler((request: Request) => waiting(request))
    )

  /** What a client reports about a pairing rather than as a step in one.
    *
    * Both ends already ignore these on the way in, so filing them apart from the exchange costs a reader nothing and
    * keeps the mailbox to the messages pairing actually depends on. See [[AccountSchema.peerDiagnostics]].
    */
  private[sessions] def isDiagnostic(kind: String): Boolean = kind == "state"

  /** The message that begins an attempt. The watcher offers and the counter answers, so an offer is the one kind that
    * says a new exchange has started and the ones before it are over.
    */
  private[sessions] def opensAnAttempt(kind: String): Boolean = kind == "offer"

  private def asUser[A](
      request: Request,
      act: (String, Request) => ZIO[Requires, Nothing, Response]
  ): ZIO[Requires & RequestContext, Nothing, Response] =
    ZIO.serviceWithZIO[RequestContext]:
      case RequestContext.Authenticated(_, user) => act(user.account, request)
      case _                                     => ZIO.succeed(noStore(Response.status(Status.Unauthorized)))

  private def post(request: Request): ZIO[Requires & RequestContext, Nothing, Response] = asUser(request, file)
  private def waiting(request: Request): ZIO[Requires & RequestContext, Nothing, Response] = asUser(request, hand)

  private def file(email: String, request: Request): ZIO[Requires, Nothing, Response] =
    val filed =
      for
        body <- request.body.asString
        signal <- ZIO.fromEither(body.fromJson[PeerSignal]).mapError(details => IllegalArgumentException(details))
        firestore <- ZIO.service[Firestore]
        named <- AccountKey.of(email)
        response <- named match
          case None          => ZIO.succeed(noStore(Response.status(Status.ServiceUnavailable)))
          case Some(account) =>
            for
              keeper <- AccountSessions.store(firestore)
              now <- Clock.instant
              _ <-
                if PeerSignalling.isDiagnostic(signal.kind) then
                  keeper.postDiagnostic(account, signal.from.toString, signal.kind, signal.body, signal.peer, now)
                else keeper.postSignal(account, signal.from.toString, signal.kind, signal.body, signal.peer, now)
              // An offer opens a fresh attempt, so everything older than the read window is finished with. Failing to
              // tidy up is not a reason to refuse the offer, which is the part the two devices are waiting on.
              _ <- ZIO
                .when(PeerSignalling.opensAnAttempt(signal.kind))(keeper.prunePeerSignals(account, now))
                .catchAll(error => ZIO.logWarningCause("Could not prune the peer post box", Cause.fail(error)))
            yield noStore(Response.status(Status.NoContent))
      yield response
    filed.foldZIO(
      error =>
        ZIO.logWarningCause("Refused a peer signal", Cause.fail(error)) *>
          ZIO.succeed(noStore(Response.status(Status.BadRequest))),
      ZIO.succeed(_)
    )

  private def hand(email: String, request: Request): ZIO[Requires, Nothing, Response] =
    val asked =
      for
        mine <- ZIO.succeed(
          if request.url.queryParams.queryParam("role").contains(PeerRole.Counter.toString) then PeerRole.Counter
          else PeerRole.Watcher
        )
        since <- ZIO.succeed(
          request.url.queryParams.queryParam("since").flatMap(value => scala.util.Try(Instant.parse(value)).toOption)
        )
        firestore <- ZIO.service[Firestore]
        named <- AccountKey.of(email)
        answer <- named match
          case None          => ZIO.succeed(PeerSignals())
          case Some(account) =>
            for
              keeper <- AccountSessions.store(firestore)
              now <- Clock.instant
              found <- keeper.signalsFor(account, mine.toString, since, now)
              (theirs, cursor) = found
            yield PeerSignals(
              theirs.map((kind, body, peer) =>
                PeerSignal(
                  if mine == PeerRole.Watcher then PeerRole.Counter else PeerRole.Watcher,
                  kind,
                  body,
                  peer
                )
              ),
              cursor
            )
      yield answer
    asked.foldZIO(
      error =>
        ZIO.logWarningCause("Could not read the peer post box", Cause.fail(error)) *>
          ZIO.succeed(noStore(Response.status(Status.BadRequest))),
      signals => ZIO.succeed(noStore(Response.json(signals.toJson)))
    )

  private def noStore(response: Response): Response = response.addHeader(Header.CacheControl.NoStore)
