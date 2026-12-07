package org.srx.manager.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPayloadCodecTest {
  private val json = Json {
    ignoreUnknownKeys = true
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
  }

  @Test
  fun encodeThenDecodeReturnsNormalizedData() {
    val data =
        BackupData(
            apps =
                mapOf(
                    "com.example.app" to
                        AppConfig(
                            users = mapOf("0" to UserProfile(enabled = true)),
                        ),
                ),
        )

    val text = BackupPayloadCodec.encode(json, data, "1.2.3")
    val restored = BackupPayloadCodec.decode(json, text)

    assertTrue(restored.apps.containsKey("com.example.app"))
    assertEquals(
        true,
        restored.apps["com.example.app"]?.users?.get("0")?.enabled,
    )
  }

  @Test
  fun snapshotRefusesLossyBackup() {
    val files = mapOf("global.json" to "{}", "file_monitor_filters.json" to "{}")
    assertTrue(BackupPayloadCodec.fromSnapshot(json, files, null).templates.isEmpty())
    val path = "apps/com.example.app.json"
    for (content in
        listOf(
            """{"future_option":true}""",
            """{"users":{"0":{"enabled":false,"_srx_uninstall_disabled_serial":12}}}""",
        )) {
      val error =
          runCatching { BackupPayloadCodec.fromSnapshot(json, files + (path to content), null) }
              .exceptionOrNull()
      assertTrue(error is java.io.IOException && error.message.orEmpty().contains(path))
    }
  }

  @Test
  fun decodeRejectsForeignBackup() {
    val text =
        BackupPayloadCodec.encode(json, BackupData(), "1.2.3")
            .replace(
                BackupPayloadCodec.Magic,
                "other.module.backup",
            )

    assertRejects(text, "不是 Storage Redirect X 备份")
  }

  @Test
  fun decodeRejectsMalformedJson() {
    assertRejects("{not-json", "备份文件不是有效 JSON")
  }

  @Test
  fun canonicalJsonKeepsWireFormat() {
    // 备份摘要按这个形式算：改动排序/空白/转义会让历史备份全部校验失败，所以用黄金串钉住。
    val element = buildJsonObject {
      put("b", 1)
      put(
          "a",
          buildJsonObject {
            put("y", true)
            put("x", "s")
          },
      )
    }

    assertEquals(
        """{"a":{"x":"s", "y":true}, "b":1}""",
        SrxConfigNormalizer.stableJson(json, element),
    )
  }

  @Test
  fun decodeAcceptsBackupWithUnknownUiField() {
    // 历史版本写过、后来从模型里删掉的 ui 字段：摘要比对的是文件里的 data 原文，
    // 所以即便当前模型不认识这个键，校验也必须能通过，否则升级后老备份全都还原不了。
    // 这里刻意用一个模型里不存在的键，不要换成 blur_effect 之类当前仍然认识的字段
    // （那样就会被反序列化吃掉，测不到"未知字段"这条路径）。
    val dataJson = buildJsonObject {
      put(
          "ui",
          buildJsonObject {
            put("removed_legacy_field", JsonPrimitive(false))
            put("dynamic_color", JsonPrimitive(true))
          },
      )
    }
    val text = payloadText(dataJson, SrxConfigNormalizer.dataElementDigest(json, dataJson))

    val restored = BackupPayloadCodec.decode(json, text)

    assertEquals(true, restored.ui?.dynamicColor)
  }

  @Test
  fun blurEffectSurvivesBackupRoundTrip() {
    // blur_effect 曾是"被删掉又加回来"的字段，容易再次被漏掉序列化：钉住往返。
    val data = BackupData(ui = BackupUiPreferences(blurEffect = false))

    val text = BackupPayloadCodec.encode(json, data, "1.2.3")
    val restored = BackupPayloadCodec.decode(json, text)

    assertEquals(false, restored.ui?.blurEffect)
  }

  @Test
  fun decodeRejectsTamperedData() {
    val dataJson = buildJsonObject { put("ui", buildJsonObject { put("dynamic_color", true) }) }
    val digest = SrxConfigNormalizer.dataElementDigest(json, dataJson)
    val tampered = buildJsonObject { put("ui", buildJsonObject { put("dynamic_color", false) }) }
    assertRejects(payloadText(tampered, digest), "备份校验失败，文件可能被改动")
  }

  /** 拼一份最小可校验的备份载荷，data 用调用方给的 JSON、摘要用调用方给的值。 */
  private fun payloadText(dataJson: kotlinx.serialization.json.JsonObject, digest: String) =
      buildJsonObject {
            put("magic", BackupPayloadCodec.Magic)
            put("schema", 2)
            put(
                "module",
                buildJsonObject {
                  put("id", BackupPayloadCodec.ModuleId)
                  put("version", "1.0.0")
                },
            )
            put("createdAt", "2026-01-01T00:00:00Z")
            put(
                "summary",
                buildJsonObject {
                  put("appCount", 0)
                  put("userCount", 0)
                },
            )
            put(
                "integrity",
                buildJsonObject {
                  put("algorithm", "SHA-256")
                  put("value", digest)
                },
            )
            put("data", dataJson)
          }
          .toString()

  private fun assertRejects(text: String, message: String) {
    val error = runCatching { BackupPayloadCodec.decode(json, text) }.exceptionOrNull()
    assertTrue(error is IllegalArgumentException)
    assertEquals(message, error?.message)
  }
}
