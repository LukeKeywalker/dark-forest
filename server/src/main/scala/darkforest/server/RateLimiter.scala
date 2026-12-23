package darkforest.server

import cats.effect.{IO, Ref}
import cats.syntax.all.*

import scala.concurrent.duration.FiniteDuration

/**
 * A small token bucket used to bound request/message rates (server/contract.md §3.1, §6):
 * synthetic test-session POSTs per peer, and WebSocket frames per connection.
 *
 * Not a production-grade limiter — M1 is loopback + synthetic — but it is real: an exhausted
 * bucket produces the documented refusals (429 over HTTP, `rateLimited` + close on the socket).
 */
final class TokenBucket private (
    capacity: Double,
    refillPerSecond: Double,
    ref: Ref[IO, (Double, Long)],
):

  def tryConsume(cost: Double = 1.0): IO[Boolean] =
    for
      now <- IO.monotonic.map(_.toNanos)
      consumed <- ref.modify { case (tokens, lastNanos) =>
        val elapsedSeconds = math.max(0.0, (now - lastNanos).toDouble / 1e9)
        val refilled = math.min(capacity, tokens + elapsedSeconds * refillPerSecond)
        if refilled >= cost then (refilled - cost, now) -> true
        else (refilled, now) -> false
      }
    yield consumed

object TokenBucket:
  def apply(capacity: Double, refillPerSecond: Double): IO[TokenBucket] =
    for
      now <- IO.monotonic.map(_.toNanos)
      ref <- Ref.of[IO, (Double, Long)]((capacity, now))
    yield new TokenBucket(capacity, refillPerSecond, ref)

  /** Test-session bucket: 20 burst, sustained 20 per 60 seconds (server/contract.md §3.1). */
  def testSessionBucket: IO[TokenBucket] = apply(20.0, 20.0 / 60.0)

  /** Per-connection WebSocket frame bucket: 60 burst, sustained 20 per second (§6). */
  def wsFrameBucket: IO[TokenBucket] = apply(60.0, 20.0)
