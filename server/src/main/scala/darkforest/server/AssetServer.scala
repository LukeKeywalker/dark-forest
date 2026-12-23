package darkforest.server

import cats.effect.IO
import org.http4s.{Header, Headers, MediaType, Response, Status}
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString

import java.nio.file.Files
import java.nio.file.Path

/**
 * Strict static asset server under the `/dark-forest/` mount (server/contract.md §4).
 *
 * Nothing outside `DF_ASSET_ROOT` is ever reachable: segments are bounded identifiers (encoded
 * form, no dots-leading, no `..`), the resolved real path must stay inside the root, and only
 * an extension allowlist is served. Dotfiles, sources, env files and directories 404.
 */
object AssetServer:

  val AllowedExtensions: Set[String] =
    Set("html", "js", "mjs", "css", "map", "json", "png", "svg", "ico", "woff", "woff2")

  private val SegmentPattern = """[A-Za-z0-9._-]{1,180}""".r

  private val FallbackContentType: MediaType = MediaType.application.`octet-stream`

  /** True when the segment is a safe, bounded identifier (never a path element). */
  def safeSegment(segment: String): Boolean =
    segment.nonEmpty
      && segment != ".."
      && !segment.startsWith(".")
      && SegmentPattern.matches(segment)

  def extensionOf(fileName: String): Option[String] =
    val dot = fileName.lastIndexOf('.')
    if dot > 0 && dot < fileName.length - 1 then Some(fileName.substring(dot + 1).toLowerCase)
    else None

  /**
   * Resolve `segments` (the URL path segments after the mount) inside `root`.
   * Returns None for anything not safely servable.
   */
  def resolve(root: Path, segments: List[String]): Option[Path] =
    if segments.isEmpty || !segments.forall(safeSegment) then None
    else
      try
        val candidate = segments.foldLeft(root)((acc, seg) => acc.resolve(seg)).normalize()
        if !candidate.startsWith(root) then None
        else
          val real = candidate.toRealPath()
          if !real.startsWith(root.toRealPath()) then None
          else if !Files.isRegularFile(real) then None
          else extensionOf(real.getFileName.toString) match
            case Some(ext) if AllowedExtensions.contains(ext) => Some(real)
            case _ => None
      catch case _: java.io.IOException => None

  def contentTypeFor(path: Path): MediaType =
    extensionOf(path.getFileName.toString).flatMap(MediaType.forExtension)
      .getOrElse(FallbackContentType)

  def responseFor(path: Path): IO[Response[IO]] =
    val bytes = IO.blocking(Files.readAllBytes(path))
    bytes.map { content =>
      Response[IO](Status.Ok)
        .withEntity(content)
        .withHeaders(
          Headers(
            `Content-Type`(contentTypeFor(path)),
            Header.Raw(CIString("X-Content-Type-Options"), "nosniff"),
            Header.Raw(CIString("X-Frame-Options"), "DENY"),
            Header.Raw(CIString("Cache-Control"), "no-store"),
          ))
    }
