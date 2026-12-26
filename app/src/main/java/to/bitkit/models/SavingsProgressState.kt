package to.bitkit.models

/** `SPARK_FAILED_PARTIAL`: Spark's balance did not move, while the selected channels still did. */
enum class SavingsProgressState {
    PROGRESS, SUCCESS, INTERRUPTED, SPARK_FAILED, SPARK_FAILED_PARTIAL;

    val isSparkFailed get() = this == SPARK_FAILED || this == SPARK_FAILED_PARTIAL
}
