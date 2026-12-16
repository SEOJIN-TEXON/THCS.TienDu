package vn.tiendu.cabin

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** A corrected translation the user saved; reused as an example in later requests. */
data class Example(val srcTag: String, val tgtTag: String, val src: String, val tgt: String)

/** A context profile: domain description, glossary, and learned examples. */
data class Profile(
    var name: String,
    var context: String,
    var glossary: String,
    val examples: MutableList<Example> = mutableListOf(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("context", context).put("glossary", glossary)
        .put("examples", JSONArray().apply {
            examples.forEach {
                put(JSONObject().put("s", it.srcTag).put("t", it.tgtTag).put("src", it.src).put("tgt", it.tgt))
            }
        })

    /**
     * The saved examples most relevant to [text] for this language pair (either direction),
     * ranked by shared words, so the model sees how this user wants similar speech translated.
     */
    fun relevantExamples(text: String, source: Lang, target: Lang, max: Int = 6): List<Example> {
        val words = tokenSet(text)
        return examples.asSequence()
            .filter { (it.srcTag == source.tag && it.tgtTag == target.tag) || (it.srcTag == target.tag && it.tgtTag == source.tag) }
            .map { ex ->
                // Orient every example as source -> target.
                val e = if (ex.srcTag == source.tag) ex else Example(ex.tgtTag, ex.srcTag, ex.tgt, ex.src)
                e to tokenSet(e.src).count { it in words }
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(max).map { it.first }.toList()
    }

    companion object {
        fun fromJson(o: JSONObject) = Profile(
            o.optString("name"), o.optString("context"), o.optString("glossary"),
            o.optJSONArray("examples")?.let { arr ->
                (0 until arr.length()).map { arr.getJSONObject(it) }.map {
                    Example(it.optString("s"), it.optString("t"), it.optString("src"), it.optString("tgt"))
                }.toMutableList()
            } ?: mutableListOf(),
        )

        /** Words (or, for scripts without spaces, character pairs) used to match examples. */
        private fun tokenSet(text: String): Set<String> {
            val t = text.lowercase()
            val words = t.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }
            return if (words.size <= 1 && t.length > 3) t.windowed(2).toSet() else words.toSet()
        }
    }
}

class ProfileStore(private val prefs: SharedPreferences) {

    fun load(): MutableList<Profile> {
        val raw = prefs.getString("profiles", null) ?: return defaults()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { Profile.fromJson(arr.getJSONObject(it)) }.toMutableList()
                .ifEmpty { defaults() }
        } catch (e: Exception) { defaults() }
    }

    fun save(list: List<Profile>) {
        prefs.edit().putString("profiles", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
    }

    var active: Int
        get() = prefs.getInt("activeProfile", 0)
        set(v) { prefs.edit().putInt("activeProfile", v).apply() }

    companion object {
        fun defaults() = mutableListOf(XNK, Profile("Không bối cảnh", "", ""))

        val XNK get() = Profile(
            name = "XNK – Hải quan",
            context = """
                Trao đổi công việc xuất nhập khẩu (XNK) giữa doanh nghiệp sản xuất ở Việt Nam và đối tác/công ty mẹ nước ngoài.
                Chủ đề thường gặp: BOM (định mức vật tư), định mức tiêu hao, sản phẩm, máy móc thiết bị, khuôn, nguyên liệu – vật tư phục vụ sản xuất; loại hình gia công, sản xuất xuất khẩu (SXXK), doanh nghiệp chế xuất (DNCX); mở tờ khai hải quan, phân luồng, kiểm hóa, thông quan; chứng từ (hợp đồng, invoice, packing list, vận đơn, C/O); Incoterms; thuế, vi phạm, xử phạt, quản lý rủi ro, kiểm tra sau thông quan.
                Dùng đúng thuật ngữ chuyên ngành hải quan – XNK. Giữ nguyên các mã và viết tắt quốc tế (HS, BOM, C/O, B/L, FOB, CIF, EXW, DAP, DDP…). Văn phong công việc, lịch sự (tiếng Hàn dùng thể 요/습니다).
                Có thể nhiều người nói cùng lúc. Người nói hay chen tiếng Anh vào câu (Việt–Anh, Hàn–Anh), ví dụ "check invoice", "confirm BOM", "shipment", "lead time".
                Nhận dạng giọng nói hay nghe nhầm: "thông qua" thường là "thông quan", "kiểm hoá"/"kiểm hóa" là kiểm tra thực tế hàng hóa của hải quan, "tờ khai" có thể bị nghe thành "tờ khải"/"tơ khai".
            """.trimIndent(),
            glossary = """
                tờ khai hải quan = 수출입 신고서 = customs declaration
                mở tờ khai / khai báo hải quan = 수출입 신고(신고서 제출) = file a customs declaration
                thông quan = 통관 = customs clearance
                kiểm hóa (kiểm tra thực tế hàng hóa) = 세관 물품 검사 = physical inspection
                phân luồng xanh / vàng / đỏ = 녹색 / 황색 / 적색 채널 = green / yellow / red channel
                kiểm tra hồ sơ = 서류 심사 = document check
                kiểm tra sau thông quan = 사후 통관 심사 = post-clearance audit
                quản lý rủi ro = 위험 관리 = risk management
                vi phạm = 위반 = violation
                xử phạt vi phạm hành chính = 행정 처벌 / 과태료 부과 = administrative penalty
                truy thu thuế = 세금 추징 = tax arrears collection
                chứng từ = 서류 / 선적 서류 = documents
                hợp đồng ngoại thương = 무역 계약서 = sales contract
                hóa đơn thương mại (invoice) = 상업송장(Invoice) = commercial invoice
                phiếu đóng gói (packing list) = 포장명세서(Packing List) = packing list
                vận đơn = 선하증권(B/L) = bill of lading
                giấy chứng nhận xuất xứ (C/O) = 원산지증명서(C/O) = certificate of origin
                mã HS = HS 코드 = HS code
                BOM / định mức vật tư = BOM(자재명세서) = bill of materials
                định mức tiêu hao / định mức = 소요량 = consumption norm
                nguyên liệu = 원자재 = raw materials
                vật tư = 부자재 = supplies
                máy móc thiết bị = 기계 설비 = machinery and equipment
                khuôn = 금형 = mold
                thành phẩm = 완제품 = finished goods
                phế liệu / phế phẩm = 스크랩 / 불량품 = scrap / rejects
                gia công = 가공(임가공) = processing / outsourcing
                sản xuất xuất khẩu (SXXK) = 수출용 원자재 수입·생산(SXXK) = import for export production
                doanh nghiệp chế xuất (DNCX) = 수출가공기업(EPE) = export processing enterprise
                báo cáo quyết toán = 원자재 사용 정산 보고 = finalization report
                tạm nhập tái xuất = 일시 수입 후 재수출 = temporary import for re-export
                kho ngoại quan = 보세창고 = bonded warehouse
                thuế nhập khẩu = 수입 관세 = import duty
                thuế GTGT = 부가가치세(VAT) = VAT
                hoàn thuế = 관세 환급 = duty refund
                miễn thuế = 면세 = duty exemption
                lô hàng = 화물 / 선적분 = shipment
                Incoterms (EXW, FOB, CIF, DAP, DDP…) = 인코텀즈 (코드 그대로) = Incoterms (keep codes)
            """.trimIndent(),
        )
    }
}
