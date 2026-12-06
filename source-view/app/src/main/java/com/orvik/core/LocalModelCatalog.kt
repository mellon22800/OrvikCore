package com.orvik.core

data class LocalModel(
    val id: String,
    val name: String,
    val description: String,
    val fileName: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String,
    val license: String
)

/**
 * Каталог отделён от загрузчика: новые GGUF-модели добавляются здесь,
 * не затрагивая механизм загрузки и хранения.
 */
object LocalModelCatalog {
    val models = listOf(
        LocalModel(
            id = "qwen35-4b-q4km",
            name = "Qwen 3.5 4B · Q4_K_M",
            description = "Текстовая GGUF-модель. Квантование Q4_K_M — компромисс между размером и качеством. Для первого запуска движка начнём с небольшого контекста.",
            fileName = "Qwen3.5-4B-Q4_K_M.gguf",
            downloadUrl = "https://huggingface.co/Canfield/Qwen3.5-4B-Q4_K_M-GGUF/resolve/main/Qwen3.5-4B-Q4_K_M.gguf",
            sizeBytes = 2_707_513_696L,
            sha256 = "25082a7dd3776cc3c741c6347d3bd04523f05796607b3fbc32fa3a25dfa1418c",
            license = "Apache 2.0"
        )
    )
}
