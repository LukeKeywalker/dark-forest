package darkforest.wire

import darkforest.wire.ingest.StrictJson
import darkforest.wire.ingest.StrictJson.JValue.*

/** A private native creation acknowledgement, never a browser frame. Only the
  * exact metadata projection is accepted. StrictJson rejects duplicate keys. */
object M9Receipt:
  def matches(body: String, uuid: String, scope: String, workspace: String, profileId: String): Boolean =
    body.length <= 8192 && StrictJson.parse(body).exists {
      case JObj(fields) => fields.toMap == Map(
        "id" -> JStr(uuid), "scope" -> JStr(scope), "workspace" -> JStr(workspace),
        "profile_id" -> JStr(profileId), "parent" -> JNull, "created" -> JBool(true))
      case _ => false
    }
