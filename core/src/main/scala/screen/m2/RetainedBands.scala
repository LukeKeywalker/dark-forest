package darkforest.screen.m2

import scala.collection.immutable.SortedMap

/**
 * Bounded band cache for the progressive forest (rewrite plan §4.3;
 * browser/m2-contract.md §5).
 *
 * A band is a stable-keyed slice of the viewport (stage + kind + region).
 * Rules:
 *  - overlap is reused by stable key: re-admitting an existing key replaces
 *    the band (fresh bytes/distance) instead of duplicating memory;
 *  - prefetch: the caller admits overscan bands (kind = Overscan) within one
 *    screen of a viewport edge, biased toward the motion direction by encoding
 *    distance from the TRAILING edge (the cache itself stays direction-free
 *    and fully deterministic);
 *  - eviction is strict: when the retained total would exceed the budget, the
 *    bands furthest from the viewport (largest `distance`) are dropped, ties
 *    broken by key, until the total fits. The incoming band is never evicted.
 *    Eviction drops geometry only — an evicted card remains selectable by ID
 *    (selection and inspector live outside this cache).
 *
 * Pure logic: no DOM, no GL, no wire. Both platforms run the same tests.
 */
object RetainedBands:

  /** Hard retained budget (browser/m2-contract.md §5): 32 MiB. */
  val BudgetBytes: Int = 32 * 1024 * 1024

  /** Stable identity of a band: reused across overlapping windows. */
  final case class BandKey(stage: ZoomStage, kind: BandKind, region: String):
    require(region.nonEmpty && region.length <= 128, s"bad band region: $region")

  final case class Band(
      key: BandKey,
      nodeIds: List[String],
      bytes: Int,
      /** Distance from the viewport (0 = visible) in world rows; overscan
       *  bands carry the distance from the trailing edge (prefetch bias). */
      distance: Int,
  ):
    require(bytes >= 0, s"negative band bytes: $bytes")
    require(distance >= 0, s"negative band distance: $distance")

  final case class Cache(
      bands: SortedMap[BandKey, Band],
      clock: Long,
  ):
    def isEmpty: Boolean = bands.isEmpty
    def size: Int = bands.size
    def keys: List[BandKey] = bands.keys.toList
    def totalBytes: Int = bands.values.foldLeft(0)(_ + _.bytes)
    def get(key: BandKey): Option[Band] = bands.get(key)

  def empty: Cache = Cache(SortedMap.empty, 0L)

  implicit val bandKeyOrder: Ordering[BandKey] =
    Ordering.by(k => (k.stage.ordinal, k.kind.ordinal, k.region))

  /**
   * Admit a band (replacing any band with the same key), then evict the
   * furthest bands until the retained total fits the budget. The incoming band
   * is always kept. Returns the new cache and the list of evicted keys.
   */
  def admit(cache: Cache, band: Band): (Cache, List[BandKey]) =
    val withBand = cache.bands.updated(band.key, band)
    val evicted = scala.collection.mutable.ListBuffer.empty[BandKey]
    var running = withBand.values.foldLeft(0)(_ + _.bytes)
    if running > BudgetBytes then
      // Furthest first; deterministic tie-break by key. The incoming key is
      // protected: it sorts last among candidates only if it is the furthest,
      // so guard explicitly.
      val candidates = withBand.toList
        .filterNot(_._1 == band.key)
        .sortBy { case (key, b) => (-b.distance, key.toString) }
      for (key, b) <- candidates if running > BudgetBytes do
        running -= b.bytes
        evicted += key
    val kept = withBand -- evicted
    (Cache(kept, cache.clock + 1), evicted.toList)

  /** Whether a key currently overlaps the viewport (distance 0 bands). */
  def visibleKeys(cache: Cache): List[BandKey] =
    cache.bands.values.filter(_.distance == 0).map(_.key).toList

  /**
   * Approximate wire bytes of a node record for budget accounting. Deliberately
   * conservative (field names + id + assignment dominate); the caller measures
   * exact encoded size from the wire text when available and may pass it in
   * place of this estimate.
   */
  def estimateNodeBytes(id: String, assignmentLength: Int, badgeLength: Int): Int =
    96 + id.length + assignmentLength + badgeLength

  /** Total bytes of a list of (id, assignmentLength, badgeLength) estimates. */
  def estimateListBytes(items: List[(String, Int, Int)]): Int =
    items.foldLeft(0)((acc, item) => acc + estimateNodeBytes(item._1, item._2, item._3))