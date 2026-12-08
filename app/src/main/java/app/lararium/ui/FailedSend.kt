package app.lararium.ui

/**
 * A send that did not complete. [sentAtMs] is when the attempt started (epoch millis,
 * 0 if unknown); Retry uses it to ask the hearth whether that exact attempt was
 * already accepted before sending anything again.
 */
data class FailedSend(
    val query: String,
    val fallbackEndpoint: String? = null,
    val sentAtMs: Long = 0L,
)
