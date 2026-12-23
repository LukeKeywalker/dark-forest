package darkforest.server

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*

/**
 * Registry of live WebSocket connections (server/contract.md §6).
 *
 * M1 has no cross-connection fanout requirement beyond "both browsers converge": each
 * connection polls the shared forest state and diffs it independently. The hub exists for
 * graceful shutdown (close every socket) and bounded observability (connection count).
 */
final class Hub private (connections: Ref[IO, Map[String, HubEntry]]):

  def register(entry: HubEntry): IO[Unit] =
    connections.update(_ + (entry.connId -> entry))

  def unregister(connId: String): IO[Unit] =
    connections.update(_ - connId)

  def count: IO[Int] = connections.get.map(_.size)

  /** Close every live socket (Close frame + stream end); used by the shutdown finalizer. */
  def shutdownAll: IO[Unit] =
    connections.get.flatMap(_.values.toList.traverse_(_.terminate))

object Hub:
  def resource: Resource[IO, Hub] =
    Resource.eval(Ref.of[IO, Map[String, HubEntry]](Map.empty).map(new Hub(_)))

final case class HubEntry(connId: String, actor: String, terminate: IO[Unit])
