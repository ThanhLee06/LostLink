package com.example.lostlink.ui.post

import android.net.Uri
import java.util.UUID

enum class PostType(val code: String, val label: String) {
    LOST("lost", "Mất đồ"),
    FOUND("found", "Nhặt được")
}

data class Category(val id: String, val label: String)

object PostCategories {
    val all = listOf(
        Category("wallet", "Ví tiền"),
        Category("student_card", "Thẻ sinh viên"),
        Category("electronics", "Điện thoại/Laptop"),
        Category("keys", "Chìa khóa"),
        Category("bag", "Balo/Túi xách"),
        Category("documents", "Giấy tờ"),
        Category("other", "Đồ dùng khác"),
    )

    /**
     * Approved legacy read aliases (e.g. old phone/laptop docs -> electronics).
     * Never map "documents" to "student_card".
     */
    val legacyAliases = mapOf(
        "phone" to "electronics",
        "laptop" to "electronics",
    )

    fun find(id: String?) = all.firstOrNull { it.id == id }

    fun normalizeId(id: String?): String? {
        val cleaned = id?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        find(cleaned)?.let { return it.id }
        return legacyAliases[cleaned]
    }

    fun findByIdOrAlias(id: String?) = find(normalizeId(id))
}

data class FormErrors(
    val title: String? = null,
    val category: String? = null,
    val description: String? = null,
    val area: String? = null,
    val time: String? = null,
    val image: String? = null
) {
    val isEmpty get() = title == null && category == null && description == null && area == null && time == null && image == null
}

data class PostFormState(
    val type: PostType = PostType.LOST,
    val title: String = "",
    val categoryId: String? = null,
    val description: String = "",
    val imageUri: Uri? = null,

    // Khu vực
    val areaChoice: AreaChoice = AreaChoice.UNKNOWN,
    val areaId: String? = null,
    val areaOtherText: String = "",
    val locationNote: String = "",

    // Thời gian
    val timeMode: TimeMode = TimeMode.UNKNOWN,
    val exactAtMillis: Long? = null,
    val rangeStartMillis: Long? = null,
    val rangeEndMillis: Long? = null,
    val timeNote: String = "",

    val errors: FormErrors = FormErrors(),
    val clientPostId: String = UUID.randomUUID().toString(),
    val isSubmitting: Boolean = false,
    val submitProgress: String? = null,
    val submitError: String? = null,
    val awaitingConfirmation: Boolean = false,
    val createdPostId: String? = null,
) {
    val hasUnsavedChanges: Boolean
        get() = title.isNotBlank() || categoryId != null || description.isNotBlank()
                || imageUri != null
                || areaId != null || areaOtherText.isNotBlank() || locationNote.isNotBlank()
                || timeMode != TimeMode.UNKNOWN
}

object PostFormValidator {
    const val TITLE_MAX = 80
    const val DESCRIPTION_MIN = 10
    const val DESCRIPTION_MAX = 500

    fun validate(s: PostFormState): FormErrors {
        val title = s.title.trim()
        val desc = s.description.trim()
        return FormErrors(
            title = when {
                title.isEmpty() -> "Nhập tên đồ, ví dụ: Ví màu nâu"
                title.length > TITLE_MAX -> "Tên đồ tối đa $TITLE_MAX ký tự"
                else -> null
            },
            category = if (PostCategories.find(s.categoryId) == null) "Chọn danh mục cho món đồ" else null,
            description = when {
                desc.length < DESCRIPTION_MIN -> "Mô tả cần ít nhất $DESCRIPTION_MIN ký tự"
                desc.length > DESCRIPTION_MAX -> "Mô tả tối đa $DESCRIPTION_MAX ký tự"
                else -> null
            },
            area = validateArea(s),
            time = validateTime(s),
            image = s.errors.image
        )
    }

    private fun validateArea(s: PostFormState): String? = when (s.areaChoice) {
        AreaChoice.KNOWN -> if (PostAreas.find(s.areaId) == null) "Chọn khu vực, hoặc chọn Không rõ" else null
        AreaChoice.OTHER -> if (s.areaOtherText.isBlank()) "Nhập tên khu vực" else null
        AreaChoice.UNKNOWN -> null
    }

    private fun validateTime(s: PostFormState): String? {
        val now = System.currentTimeMillis()
        return when (s.timeMode) {
            TimeMode.EXACT -> {
                val at = s.exactAtMillis
                when {
                    at == null -> "Chọn ngày và giờ, hoặc chọn Không nhớ"
                    at > now -> "Thời điểm không thể ở tương lai"
                    else -> null
                }
            }
            TimeMode.RANGE -> {
                val st = s.rangeStartMillis
                val en = s.rangeEndMillis
                when {
                    st == null || en == null -> "Chọn đủ thời điểm bắt đầu và kết thúc"
                    st > en -> "Thời điểm bắt đầu không được sau kết thúc"
                    en > now -> "Thời điểm không thể ở tương lai"
                    else -> null
                }
            }
            TimeMode.DESCRIBED -> if (s.timeNote.isBlank()) "Nhập mô tả thời gian, ví dụ: sáng nay" else null
            TimeMode.UNKNOWN -> null
        }
    }

    private val longDigits = Regex("\\d{9,}")
    fun looksSensitive(text: String) = longDigits.containsMatchIn(text.replace(" ", ""))
}
