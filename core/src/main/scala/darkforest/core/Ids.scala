package darkforest.core

/**
 * Domain identifiers for the DarkForest core (rewrite plan §1/§3).
 *
 * Plain case classes over String (no `AnyVal`, no third-party deps) so the module stays a
 * pure Scala-runtime source that both the JVM/JS cross-build and the Stainless harness can
 * consume verbatim. IDs are opaque at the boundary: the wire layer validates their shape
 * (see `darkforest.wire.Validate`) before they reach here.
 */
final case class ForestId(value: String)
final case class ActorId(value: String)
final case class ConversationId(value: String)
final case class WorkspaceId(value: String)
final case class CommandId(value: String)