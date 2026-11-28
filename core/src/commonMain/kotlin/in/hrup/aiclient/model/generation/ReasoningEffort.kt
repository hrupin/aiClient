package `in`.hrup.aiclient.model.generation

/** Model-specific reasoning effort. A provider may support only a subset of these levels. */
enum class ReasoningEffort {
    NONE,
    MINIMAL,
    LOW,
    MEDIUM,
    HIGH,
    XHIGH,
    MAX,
}
