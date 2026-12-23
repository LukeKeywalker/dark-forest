package darkforest.server

import darkforest.core.{Command, CommandId, ConversationId, ForestId, Intent}
import darkforest.screen.ObservedClaim
import darkforest.wire.{Validate, WireIntent}

/**
 * Stable, pure validation + translation of synthetic claim/release wire commands into core
 * [[Command]]s (server/contract.md §8).
 *
 * This is the single canonical mapping used by the production WebSocket path. Laws/e2e can call
 * it directly to verify that decision changes stay wire-compatible — e.g. validation of
 * synthetic claim request ids (conversation id vocabulary, bounded command ids, non-negative
 * pinned observations) — with no dev-only or agent logic in the server production path.
 *
 * Structure (charset/length) is validated with the wire layer's own [[Validate]] vocabulary so
 * there is one source of truth; semantics (grant/lifecycle) stay in the store via
 * `Policy.eligibility` + `Decision.decide` and are deliberately NOT re-derived here.
 */
object SyntheticClaimRequests:

  enum Rejection:
    case MissingActor
    case BadCommandId
    case BadConversationId
    case BadObservedRevision
    case NotAClaimCommand

  private val CommandIdMax: Int = 128

  /**
   * @param actor the server-validated session actor (never client-supplied frame content)
   * @return the core command bound to `(forestId, actor, commandId)`, or a closed rejection
   */
  def validate(
      forestId: ForestId,
      actor: String,
      commandId: String,
      intent: WireIntent,
  ): Either[Rejection, Command] =
    Validate.actor(actor).toRight(Rejection.MissingActor).flatMap { actorValue =>
      Validate.bounded(commandId, CommandIdMax).toRight(Rejection.BadCommandId).flatMap { cmdId =>
        intent match
          case WireIntent.ClaimConversation(target) =>
            claimTarget(target).map { validated =>
              Command(forestId, darkforest.core.ActorId(actorValue), CommandId(cmdId),
                ConversationId(validated.conversationId), Intent.Claim(validated.observedRev))
            }
          case WireIntent.ReleaseClaim(target) =>
            claimTarget(target).map { validated =>
              Command(forestId, darkforest.core.ActorId(actorValue), CommandId(cmdId),
                ConversationId(validated.conversationId), Intent.Release(validated.observedRev))
            }
          case WireIntent.HistoryRequested(_) =>
            Left(Rejection.NotAClaimCommand)
      }
    }

  private def claimTarget(target: ObservedClaim): Either[Rejection, ObservedClaim] =
    Validate.conversationId(target.conversationId).toRight(Rejection.BadConversationId).flatMap { _ =>
      if target.observedRev >= 0L then Right(target)
      else Left(Rejection.BadObservedRevision)
    }
