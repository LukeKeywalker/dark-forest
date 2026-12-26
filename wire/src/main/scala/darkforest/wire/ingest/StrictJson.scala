package darkforest.wire.ingest

/**
 * Strict JSON scanner/parser for the M3 producer ingest boundary
 * (contract: `server/m3-ingest.md` §1.1/§3.3). Cross-built JVM + JS: pure Scala runtime only,
 * no platform types, no reflection, no Java serialization.
 *
 * Why not plain `ujson.read`: the pinned ujson parser (3.3.1) silently keeps the last of
 * duplicate object keys, cannot distinguish the integer literal `1` from the float literal
 * `1.0` (Python `type(x) is int` parity for `timeout_ms`/`exit_code`), has no nesting-depth
 * bound and does not reject raw control characters or embedded NUL. The producer contract
 * (`darkforest/web/ingestion.py` + `server/m3-ingest.md`) requires all four to be rejected.
 * The ENCODE path in [[ProducerJson]] uses the pinned ujson builders; this parser is the
 * decode side only. It subsumes (and strengthens) the raw-text duplicate-key pre-scan
 * precedent of `WireCodec.findDuplicateKey`.
 *
 * Enforced grammar (RFC 8259 exactly, plus DarkForest strictness):
 *  - whitespace only space / tab / CR / LF; whole input consumed; no trailing content;
 *  - no leading zeros, no `+`, no hex, no `Infinity`/`NaN` literals;
 *  - raw control characters (< 0x20) inside strings rejected;
 *  - duplicate object keys rejected at ANY depth (`duplicateKey`);
 *  - nesting deeper than [[StrictJson.MaxDepth]] rejected (`depthExceeded`); wide containers
 *    (more than [[StrictJson.MaxContainerItems]] items) rejected (`tooManyItems`); sibling
 *    iteration is a `while` loop — deep/wide containers never stack-overflow;
 *  - embedded NUL (raw or via a U+0000 escape) and lone/unpaired surrogates (raw or via
 *    U+XXXX escapes) rejected (`badString`); valid astral pairs round-trip;
 *  - integer literals with magnitude > 2^53-1 rejected (`unsafeNumber`); float literals
 *    parsing to non-finite values (e.g. `1e999`) rejected (`badNumber`); float literals whose
 *    value is a WHOLE number with |value| >= 2^53 rejected (`unsafeNumber` — the integer-form
 *    of the same value is rejected by the digit bound, so the float-form of it must be too);
 *  - malformed decimal/exponent grammar (`1.`, `1.e2`, `1.5e`, `.5`, `+1`, ...) rejected
 *    (`malformed`) — never silently accepted.
 *
 * Every failure is a `Left` closed code — parsing never throws and never embeds input text.
 */
private[wire] object StrictJson:

  /** Maximum nesting depth (containers). Real producer shapes nest <= 5; 32 is generous. */
  val MaxDepth: Int = 32

  /**
   * Per-container item cap. Generous: real producer shapes carry <= a few dozen items; a
   * 1 MiB body holds at most ~524288 tokens, so this bound fires ONLY on adversarial input
   * and keeps per-container parse work bounded. Sibling loops are iterative (below).
   */
  val MaxContainerItems: Int = 65536

  private val MaxSafeIntegerDigits: Int = 16
  private val MaxSafeInteger: String = "9007199254740991" // 2^53 - 1

  /**
   * 2^53 as a Double (exact). A WHOLE double with |value| >= this bound cannot round-trip as
   * an exact integer, and the integer-form of such a value is already rejected by
   * [[StrictJson.isSafeInteger]] — the float-form of the same value must be rejected too
   * (decode-side symmetry; otherwise the store would receive unsafe clocks/fields).
   */
  private[ingest] val UnsafeWholeDoubleBound: Double = 9007199254740992.0

  def parse(text: String): Either[String, JValue] =
    new Parser(text).parseTop()

  // ------------------------------------------------------------------ AST

  /**
   * Internal JSON AST. `JInt` keeps the canonical digit string (no leading zeros, grammar
   * enforced) with a sign flag so integer-form stays distinguishable from `JFloat` and the
   * 2^53 safety bound is checked at parse time; `JFloat` values are guaranteed finite.
   */
  enum JValue:
    case JNull
    case JBool(value: Boolean)
    case JInt(negative: Boolean, digits: String)
    case JFloat(value: Double)
    case JStr(value: String)
    case JArr(items: Vector[JValue])
    case JObj(entries: Vector[(String, JValue)])

  object JValue:
    /** Exact Double of a numeric AST node (caller must have type-checked JInt/JFloat). */
    def asDouble(jv: JValue): Option[Double] = jv match
      case JFloat(d) => Some(d)
      case JInt(false, digits) => Some(digits.toLong.toDouble)
      case JInt(true, digits) => Some(-digits.toLong.toDouble)
      case _ => None

    /** Exact Long of an integer-form AST node (digits are <= 2^53-1, so always in range). */
    def asLong(jv: JValue): Option[Long] = jv match
      case JInt(false, digits) => Some(digits.toLong)
      case JInt(true, digits) => Some(-digits.toLong)
      case _ => None

    /** Integer-form AST node narrowed to the signed 32-bit range, else None. */
    def asBoundedInt(jv: JValue): Option[Int] = JValue.asLong(jv).flatMap { l =>
      if l >= -2147483648L && l <= 2147483647L then Some(l.toInt) else None
    }

  // ------------------------------------------------------------------ parser

  private final class Parser(text: String):
    import JValue.* // enum case names (JStr/JObj/...) are companion members, not auto-scoped here
    private val n: Int = text.length
    private var pos: Int = 0
    private var depth: Int = 0

    def parseTop(): Either[String, JValue] =
      parseValue().flatMap { value =>
        skipWs()
        if atEnd then Right(value) else Left("malformed")
      }

    private def atEnd: Boolean = pos >= n

    private def skipWs(): Unit =
      while !atEnd do
        text.charAt(pos) match
          case ' ' | '\t' | '\r' | '\n' => pos += 1
          case _ => return
      ()

    private def eat(c: Char): Boolean =
      if !atEnd && text.charAt(pos) == c then { pos += 1; true } else false

    private def isAsciiDigit(c: Char): Boolean = c >= '0' && c <= '9'

    private def isHexDigit(c: Char): Boolean =
      (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')

    private def hexValue(c: Char): Int =
      if c >= '0' && c <= '9' then c - '0'
      else if c >= 'a' && c <= 'f' then c - 'a' + 10
      else c - 'A' + 10

    private def parseValue(): Either[String, JValue] =
      skipWs()
      if atEnd then Left("malformed")
      else
        text.charAt(pos) match
          case '{' => parseObject()
          case '[' => parseArray()
          case '"' => parseString().map(JStr(_))
          case 't' => parseLiteral("true", JBool(true))
          case 'f' => parseLiteral("false", JBool(false))
          case 'n' => parseLiteral("null", JNull)
          case c if c == '-' || isAsciiDigit(c) => parseNumber()
          case _ => Left("malformed")

    private def parseLiteral(word: String, value: JValue): Either[String, JValue] =
      var matches = pos + word.length <= n
      var i = 0
      while matches && i < word.length do
        if text.charAt(pos + i) != word.charAt(i) then matches = false
        i += 1
      if matches then { pos += word.length; Right(value) } else Left("malformed")

    private def parseObject(): Either[String, JValue] =
      pos += 1 // '{'
      depth += 1
      try
        if depth > MaxDepth then Left("depthExceeded")
        else
          skipWs()
          if atEnd then Left("malformed")
          else if text.charAt(pos) == '}' then { pos += 1; Right(JObj(Vector.empty)) }
          else
            val seen = scala.collection.mutable.Set.empty[String]
            val builder = Vector.newBuilder[(String, JValue)]
            var error: Option[String] = None
            var more = true
            var count = 0
            // Iterative sibling loop: wide containers must never stack-overflow.
            while more && error.isEmpty do
              skipWs()
              if atEnd || text.charAt(pos) != '"' then error = Some("malformed")
              else
                parseString() match
                  case Left(err) => error = Some(err)
                  case Right(key) =>
                    if seen.contains(key) then error = Some("duplicateKey")
                    else
                      seen += key
                      skipWs()
                      if !eat(':') then error = Some("malformed")
                      else
                        parseValue() match
                          case Left(err) => error = Some(err)
                          case Right(value) =>
                            count += 1
                            if count > MaxContainerItems then error = Some("tooManyItems")
                            else
                              builder += ((key, value))
                              skipWs()
                              if eat(',') then ()
                              else if eat('}') then more = false
                              else error = Some("malformed")
            error match
              case Some(err) => Left(err)
              case None => Right(JObj(builder.result()))
      finally depth -= 1

    private def parseArray(): Either[String, JValue] =
      pos += 1 // '['
      depth += 1
      try
        if depth > MaxDepth then Left("depthExceeded")
        else
          skipWs()
          if atEnd then Left("malformed")
          else if text.charAt(pos) == ']' then { pos += 1; Right(JArr(Vector.empty)) }
          else
            val builder = Vector.newBuilder[JValue]
            var error: Option[String] = None
            var more = true
            var count = 0
            // Iterative sibling loop: wide containers must never stack-overflow.
            while more && error.isEmpty do
              parseValue() match
                case Left(err) => error = Some(err)
                case Right(value) =>
                  count += 1
                  if count > MaxContainerItems then error = Some("tooManyItems")
                  else
                    builder += value
                    skipWs()
                    if eat(',') then ()
                    else if eat(']') then more = false
                    else error = Some("malformed")
            error match
              case Some(err) => Left(err)
              case None => Right(JArr(builder.result()))
      finally depth -= 1

    /**
     * String body; `pos` is on the opening quote. Rejects raw control characters, embedded
     * NUL (raw or escaped), lone/unpaired surrogates (raw or escaped) and invalid escapes.
     * Valid astral pairs are preserved verbatim.
     */
    private def parseString(): Either[String, String] =
      pos += 1 // opening '"'
      val sb = new StringBuilder
      var error: Option[String] = None
      var done = false
      while !done && error.isEmpty do
        if atEnd then error = Some("malformed")
        else
          val c = text.charAt(pos)
          if c == '"' then
            pos += 1
            done = true
          else if c == '\\' then
            pos += 1
            parseEscape(sb, (cp: Int) => sb.append(cp.toChar)) match
              case Left(e) => error = Some(e)
              case Right(true) => () // simple escape appended
              case Right(false) => error = Some("badString") // NUL or lone surrogate reported
          else if c < ' ' then error = Some("malformed") // raw control character
          else if c >= '\ud800' && c <= '\udbff' then
            // raw high surrogate: must be paired with a raw low surrogate
            if pos + 1 < n && text.charAt(pos + 1) >= '\udc00' && text.charAt(pos + 1) <= '\udfff' then
              sb.append(c).append(text.charAt(pos + 1))
              pos += 2
            else error = Some("badString")
          else if c >= '\udc00' && c <= '\udfff' then error = Some("badString") // raw lone low
          else
            sb.append(c)
            pos += 1
      error match
        case Some(e) => Left(e)
        case None => Right(sb.toString)

    /**
     * Escape body; `pos` is on the character after the backslash. The `append` callback
     * receives non-surrogate code points; surrogate pairing is handled here (a pair is
     * appended as two chars through the callback twice — the callback appends Chars).
     * `Right(false)` signals a rejected code point (NUL / lone surrogate).
     */
    private def parseEscape(sb: StringBuilder, append: Int => Unit): Either[String, Boolean] =
      if atEnd then Left("malformed")
      else
        text.charAt(pos) match
          case '"' => sb.append('"'); pos += 1; Right(true)
          case '\\' => sb.append('\\'); pos += 1; Right(true)
          case '/' => sb.append('/'); pos += 1; Right(true)
          case 'b' => sb.append('\b'); pos += 1; Right(true)
          case 'f' => sb.append('\f'); pos += 1; Right(true)
          case 'n' => sb.append('\n'); pos += 1; Right(true)
          case 'r' => sb.append('\r'); pos += 1; Right(true)
          case 't' => sb.append('\t'); pos += 1; Right(true)
          case 'u' =>
            pos += 1
            if pos + 4 > n || !isHexDigit(text.charAt(pos)) || !isHexDigit(text.charAt(pos + 1)) ||
                !isHexDigit(text.charAt(pos + 2)) || !isHexDigit(text.charAt(pos + 3))
            then Left("malformed")
            else
              val cp = (hexValue(text.charAt(pos)) << 12) | (hexValue(text.charAt(pos + 1)) << 8) |
                (hexValue(text.charAt(pos + 2)) << 4) | hexValue(text.charAt(pos + 3))
              pos += 4
              if cp == 0 then Right(false) // embedded NUL
              else if cp >= 0xD800 && cp <= 0xDBFF then
                // high surrogate: a paired low-surrogate escape must follow
                if pos + 6 > n || text.charAt(pos) != '\\' || text.charAt(pos + 1) != 'u' ||
                    !isHexDigit(text.charAt(pos + 2)) || !isHexDigit(text.charAt(pos + 3)) ||
                    !isHexDigit(text.charAt(pos + 4)) || !isHexDigit(text.charAt(pos + 5))
                then Right(false)
                else
                  val cp2 = (hexValue(text.charAt(pos + 2)) << 12) | (hexValue(text.charAt(pos + 3)) << 8) |
                    (hexValue(text.charAt(pos + 4)) << 4) | hexValue(text.charAt(pos + 5))
                  if cp2 >= 0xDC00 && cp2 <= 0xDFFF then
                    append(cp)
                    pos += 2 // skip the two-character escape prefix
                    append(cp2)
                    pos += 4
                    Right(true)
                  else Right(false)
              else if cp >= 0xDC00 && cp <= 0xDFFF then Right(false) // lone low surrogate
              else
                append(cp)
                Right(true)
          case _ => Left("malformed")

    private def parseNumber(): Either[String, JValue] =
      val start = pos
      val negative = !atEnd && text.charAt(pos) == '-'
      if negative then pos += 1
      val intStart = pos
      if atEnd then Left("malformed")
      else if text.charAt(pos) == '0' then
        pos += 1
        if !atEnd && isAsciiDigit(text.charAt(pos)) then Left("malformed") // leading zero
        else parseNumberTail(start, intStart, negative)
      else if text.charAt(pos) >= '1' && text.charAt(pos) <= '9' then
        while !atEnd && isAsciiDigit(text.charAt(pos)) do pos += 1
        parseNumberTail(start, intStart, negative)
      else Left("malformed")

    private def parseNumberTail(start: Int, intStart: Int, negative: Boolean): Either[String, JValue] =
      // Short-circuiting parts: a malformed decimal/exponent MUST abort (an expression-only
      // `Left(...)` would be discarded and the literal silently accepted — e.g. `1.` as 1.0).
      fracDigits().flatMap { sawFrac =>
        expDigits().flatMap { sawExp =>
          if sawFrac || sawExp then
            val literal = text.substring(start, pos)
            scala.util.Try(literal.toDouble).toOption match
              case Some(d) if !d.isNaN && !d.isInfinite =>
                if d == math.rint(d) && math.abs(d) >= UnsafeWholeDoubleBound then
                  Left("unsafeNumber")
                else Right(JFloat(d))
              case _ => Left("badNumber")
          else
            val digits = text.substring(intStart, pos)
            if !isSafeInteger(digits) then Left("unsafeNumber")
            else Right(JInt(negative, digits))
        }
      }

    /** Fractional part, if present: digits are MANDATORY after '.' (`1.` / `1.x` malformed).
     *  Returns whether the '.' was seen. */
    private def fracDigits(): Either[String, Boolean] =
      if !atEnd && text.charAt(pos) == '.' then
        pos += 1
        if !atEnd && isAsciiDigit(text.charAt(pos)) then
          while !atEnd && isAsciiDigit(text.charAt(pos)) do pos += 1
          Right(true)
        else Left("malformed")
      else Right(false)

    /** Exponent part, if present: optional sign, digits MANDATORY (`1.e2` / `1e` malformed).
     *  Returns whether the exponent was seen. */
    private def expDigits(): Either[String, Boolean] =
      if !atEnd && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E') then
        pos += 1
        if !atEnd && (text.charAt(pos) == '-' || text.charAt(pos) == '+') then pos += 1
        if !atEnd && isAsciiDigit(text.charAt(pos)) then
          while !atEnd && isAsciiDigit(text.charAt(pos)) do pos += 1
          Right(true)
        else Left("malformed")
      else Right(false)

    /**
     * Integer-literal safety: digits are canonical (no leading zeros, grammar enforced), so
     * length-first then lexicographic comparison against 2^53-1 decides exact Double
     * representability without big integers (same-length digit strings compare as numbers).
     */
    private def isSafeInteger(digits: String): Boolean =
      digits.length < MaxSafeIntegerDigits ||
        (digits.length == MaxSafeIntegerDigits && digits <= MaxSafeInteger)
