package darkforest.screen

/**
 * The closed vocabulary of typed message keys and refusal codes (rewrite plan §2/§3).
 *
 * Controls and refusals only ever use these keys. Translations to wire strings are
 * exhaustive `match`es: a new case without a translation is a compile error.
 */
enum MessageKey:
  case SearchChanged
  case WorkspaceFilterChanged
  case FailedOnlyToggled
  case PlantRequested
  case ZoomChanged
  case SelectNode
  case RefreshSelection
  case ClaimConversation
  case ReleaseClaim
  case HistoryRequested

object MessageKey:
  /** Exhaustive translation to the wire key published in browser/contract.md §5. */
  def wireKey(key: MessageKey): String = key match
    case MessageKey.SearchChanged          => "searchChanged"
    case MessageKey.WorkspaceFilterChanged => "workspaceFilterChanged"
    case MessageKey.FailedOnlyToggled      => "failedOnlyToggled"
    case MessageKey.PlantRequested         => "plantRequested"
    case MessageKey.ZoomChanged            => "zoomChanged"
    case MessageKey.SelectNode             => "selectNode"
    case MessageKey.RefreshSelection       => "refreshSelection"
    case MessageKey.ClaimConversation      => "claimConversation"
    case MessageKey.ReleaseClaim           => "releaseClaim"
    case MessageKey.HistoryRequested       => "historyRequested"

  /** Keys that may travel as server commands (mutations and reads with a target). */
  def commandKeys: Set[MessageKey] =
    Set(ClaimConversation, ReleaseClaim, HistoryRequested)

enum RefusalCode:
  case ProtocolMismatch
  case Unauthenticated
  case ForbiddenWorkspace
  case RateLimited
  case BadRequest

object RefusalCode:
  /** Exhaustive translation to the wire refusal code (browser/contract.md §5). */
  def wireKey(code: RefusalCode): String = code match
    case RefusalCode.ProtocolMismatch     => "protocolMismatch"
    case RefusalCode.Unauthenticated      => "unauthenticated"
    case RefusalCode.ForbiddenWorkspace   => "forbiddenWorkspace"
    case RefusalCode.RateLimited          => "rateLimited"
    case RefusalCode.BadRequest           => "badRequest"

  def fromWire(wire: String): Option[RefusalCode] = wire match
    case "protocolMismatch"  => Some(ProtocolMismatch)
    case "unauthenticated"   => Some(Unauthenticated)
    case "forbiddenWorkspace" => Some(ForbiddenWorkspace)
    case "rateLimited"       => Some(RateLimited)
    case "badRequest"        => Some(BadRequest)
    case _                   => None