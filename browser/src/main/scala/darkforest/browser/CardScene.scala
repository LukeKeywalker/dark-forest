package darkforest.browser

import scala.scalajs.js

/**
 * The single real WebGL2 card renderer for M1 (rewrite plan §4.6 and milestone 1:
 * "one WebGL card"). Draws one card quad for the selected conversation and rebuilds
 * from retained data after context loss.
 *
 * Accessible fallback: the Laminar list in ForestApp renders the same bounded range,
 * so the canvas is an enhancement, never the only representation.
 */
final class CardScene(canvas: js.Dynamic):
  private var gl: js.Dynamic = null
  private var program: js.Dynamic = null
  private var cornerBuffer: js.Dynamic = null
  private var rowBuffer: js.Dynamic = null
  private var dpr = 1.0

  private val vertexSource =
    """#version 300 es
      |precision highp float;
      |layout(location = 0) in vec2 aCorner;
      |layout(location = 1) in float aRow;
      |layout(location = 2) in float aOwner;
      |layout(location = 3) in float aState;
      |uniform float uRowHeight;
      |uniform float uViewportHeight;
      |out float vShade;
      |out float vOwner;
      |out float vState;
      |out vec2 vUv;
      |void main() {
      |  float y = 1.0 - (aRow * uRowHeight + 2.0) / uViewportHeight;
      |  gl_Position = vec4(aCorner.x * 0.9, y - aCorner.y * (uRowHeight - 4.0) / uViewportHeight, 0.0, 1.0);
      |  vShade = 0.85 + 0.15 * aCorner.y;
      |  vOwner = aOwner;
      |  vState = aState;
      |  vUv = aCorner * 0.5 + 0.5;
      |}
      |""".stripMargin

  private val fragmentSource =
    """#version 300 es
      |precision highp float;
      |in float vShade;
      |in float vOwner;
      |in float vState;
      |in vec2 vUv;
      |out vec4 color;
      |void main() {
      |  // The card is not a static quad: lifecycle state tints the body, an owner
      |  // adds a warm border + fill accent, so the selected row visibly reflects
      |  // its server-observed state (M1: failed / active / finished + ownership).
      |  vec3 base = vec3(0.09, 0.16, 0.12) * vShade;
      |  if (vState > 0.5 && vState < 1.5) base = mix(base, vec3(0.34, 0.13, 0.10), 0.65); // failed
      |  else if (vState > 1.5 && vState < 2.5) base = mix(base, vec3(0.10, 0.20, 0.30), 0.45); // active
      |  else if (vState > 2.5) base = mix(base, vec3(0.12, 0.24, 0.14), 0.35); // finished
      |  float border = 1.0 - step(0.06, min(min(vUv.x, 1.0 - vUv.x), min(vUv.y, 1.0 - vUv.y)));
      |  vec3 owned = vec3(0.85, 0.68, 0.20);
      |  vec3 rgb = base;
      |  if (vOwner > 0.5) rgb = mix(rgb, owned, border * 0.9 + 0.12);
      |  color = vec4(rgb, 1.0);
      |}
      |""".stripMargin

  /** True when WebGL2 is actually active; the app keeps the list-only fallback otherwise. */
  def available: Boolean = init() != null

  private def init(): js.Dynamic =
    if gl == null then
      val context = canvas.getContext("webgl2")
      if js.isUndefined(context) || context == null then return null
      gl = context
      program = buildProgram()
      cornerBuffer = gl.createBuffer()
      CardScene.bumpAlloc("buffers")
      rowBuffer = gl.createBuffer()
      CardScene.bumpAlloc("buffers")
      dpr = js.Dynamic.global.devicePixelRatio.asInstanceOf[Double]
      uploadCorners()
    gl

  private def buildProgram(): js.Dynamic =
    val vertex = compile(gl.VERTEX_SHADER, vertexSource)
    val fragment = compile(gl.FRAGMENT_SHADER, fragmentSource)
    val prog = gl.createProgram()
    CardScene.bumpAlloc("programs")
    gl.attachShader(prog, vertex)
    gl.attachShader(prog, fragment)
    gl.linkProgram(prog)
    if !gl.getProgramParameter(prog, gl.LINK_STATUS).asInstanceOf[Boolean] then
      js.Dynamic.global.console.error("card scene link failed")
    // A linked program keeps its own compiled copy, so the shader objects are only
    // needed until the link completes. Dispose them here instead of leaking them for
    // the life of the context (WebGL keeps a shader alive until deleteShader even once
    // the program drops its references). c9 counts shader create/delete, so a shader
    // that is never deleted would surface as allocated - freed > 3.
    gl.deleteShader(vertex)
    CardScene.bumpFree("shaders")
    gl.deleteShader(fragment)
    CardScene.bumpFree("shaders")
    prog

  private def compile(kind: js.Dynamic, source: String): js.Dynamic =
    val shader = gl.createShader(kind)
    CardScene.bumpAlloc("shaders")
    gl.shaderSource(shader, source)
    gl.compileShader(shader)
    shader

  private def uploadCorners(): Unit =
    // Unit quad corners as a real typed array (Float32Array), not a JS array of boxes.
    import js.typedarray.Float32Array
    val corners = Float32Array(js.Array(-1.0f, -1.0f, 1.0f, -1.0f, -1.0f, 1.0f, 1.0f, 1.0f))
    gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
    gl.bufferData(gl.ARRAY_BUFFER, corners, gl.STATIC_DRAW)

  /** Size the drawing buffer to the element and device pixel ratio. */
  def resize(width: Double, height: Double): Unit =
    if init() != null && width > 0 && height > 0 then
      canvas.width = (width * dpr).toInt
      canvas.height = (height * dpr).toInt

  /** Draw the selected card at the given row; called on demand, never in a loop.
   *  The instance data carries the observed lifecycle state and ownership so the
   *  card visibly reflects the server's view, not a static quad. */
  def drawRow(row: Int, viewportHeight: Double, state: String, owner: Boolean): Unit =
    if init() == null then ()
    else
      val width = canvas.width.asInstanceOf[Double]
      val height = canvas.height.asInstanceOf[Double]
      gl.viewport(0, 0, width.toInt, height.toInt)
      gl.clearColor(0.04, 0.07, 0.05, 1.0)
      gl.clear(gl.COLOR_BUFFER_BIT)
      gl.useProgram(program)
      val rowHeight = 72.0
      gl.uniform1f(gl.getUniformLocation(program, "uRowHeight"), rowHeight)
      gl.uniform1f(gl.getUniformLocation(program, "uViewportHeight"), viewportHeight)
      gl.bindBuffer(gl.ARRAY_BUFFER, cornerBuffer)
      gl.enableVertexAttribArray(0)
      gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 0, 0)
      import js.typedarray.Float32Array
      gl.bindBuffer(gl.ARRAY_BUFFER, rowBuffer)
      // One interleaved instance record: [rowOffset, ownerFlag, stateCode].
      val stateCode = state match
        case "failed" => 1.0f
        case "active" | "running" => 2.0f
        case "finished" | "done" => 3.0f
        case _ => 0.0f
      val instance = Float32Array(js.Array(row.toFloat, if owner then 1.0f else 0.0f, stateCode))
      val stride = 3 * 4 // bytes
      gl.bufferData(gl.ARRAY_BUFFER, instance, gl.STREAM_DRAW)
      gl.enableVertexAttribArray(1)
      gl.vertexAttribPointer(1, 1, gl.FLOAT, false, stride, 0)
      gl.vertexAttribDivisor(1, 1)
      gl.enableVertexAttribArray(2)
      gl.vertexAttribPointer(2, 1, gl.FLOAT, false, stride, 4)
      gl.vertexAttribDivisor(2, 1)
      gl.enableVertexAttribArray(3)
      gl.vertexAttribPointer(3, 1, gl.FLOAT, false, stride, 8)
      gl.vertexAttribDivisor(3, 1)
      gl.drawArraysInstanced(gl.TRIANGLE_STRIP, 0, 4, 1)

  def dispose(): Unit =
    if gl != null then
      if cornerBuffer != null then
        gl.deleteBuffer(cornerBuffer)
        CardScene.bumpFree("buffers")
      if rowBuffer != null then
        gl.deleteBuffer(rowBuffer)
        CardScene.bumpFree("buffers")
      if program != null then
        gl.deleteProgram(program)
        CardScene.bumpFree("programs")
    gl = null
    program = null
    cornerBuffer = null
    rowBuffer = null

object CardScene:
  /** Real live-resource accounting exposed as window.__dfGl: the reload harness
   *  (check c9) counts ACTUAL GL create/delete calls across HMR cycles, never mere
   *  flags. allocated - freed == live buffers + programs + shaders at all times.
   *
   *  The counters are WINDOW-SCOPED on purpose. Every HMR hot replacement loads a
   *  fresh ES module with a fresh CardScene companion object; keeping the counters in
   *  the object (as an earlier revision did) reset them on every remount, so the old
   *  scene's frees were invisible and c9 could never observe that a previous scene
   *  leaked (freed stayed 0). One counters object shared on `window` makes
   *  allocated/freed cumulative across every mount generation, so "the prior scene's
   *  objects were really freed" (freed > 0, and allocated - freed == the 3 objects
   *  the live scene retains: 2 buffers + 1 program) is measurable at the wire.
   *  Shaders are counted too and disposed right after the link, so a shader that is
   *  never deleted would push allocated - freed above 3. */
  private def counters(): js.Dynamic =
    val win = js.Dynamic.global.window
    val existing = win.__dfGlCounters
    if js.isUndefined(existing) then
      val created = js.Dynamic.literal(buffers = 0, programs = 0, shaders = 0, allocated = 0, freed = 0)
      win.__dfGlCounters = created
      created
    else
      existing

  private def num(d: js.Dynamic): Double = d.asInstanceOf[Double]

  private def publish(): Unit =
    val c = counters()
    js.Dynamic.global.window.__dfGl = js.Dynamic.literal(
      buffers = c.buffers, programs = c.programs, shaders = c.shaders,
      allocated = c.allocated, freed = c.freed)

  private def bumpAlloc(kind: String): Unit =
    val c = counters()
    if kind == "buffers" then c.buffers = num(c.buffers) + 1.0
    else if kind == "programs" then c.programs = num(c.programs) + 1.0
    else c.shaders = num(c.shaders) + 1.0
    c.allocated = num(c.allocated) + 1.0
    publish()

  private def bumpFree(kind: String): Unit =
    val c = counters()
    if kind == "buffers" then c.buffers = num(c.buffers) - 1.0
    else if kind == "programs" then c.programs = num(c.programs) - 1.0
    else c.shaders = num(c.shaders) - 1.0
    c.freed = num(c.freed) + 1.0
    publish()