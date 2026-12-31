package com.example.deepseekclient.data

/**
 * Loop guard for agent turns without a step cap: the turn ends when the model stops calling tools or
 * when [maxDuplicateSteps] consecutive steps produced only tool outputs that were already sent to the model
 * (identical calls / answers), which means the model is stuck repeating itself.
 */
class AgentLoopGuard(private val maxDuplicateSteps: Int = DEFAULT_MAX_DUPLICATE_STEPS) {
    private val seen = HashSet<String>()

    var duplicateSteps: Int = 0
        private set

    /** Records the outputs of one step; returns true when the loop should stop. */
    fun record(outputs: List<String>): Boolean {
        val addedNew = outputs.any { seen.add(it) }
        duplicateSteps = if (addedNew) 0 else duplicateSteps + 1
        return duplicateSteps >= maxDuplicateSteps.coerceAtLeast(1)
    }

    /** Registers outputs without changing the streak (e.g. results that arrived from parallel jobs). */
    fun observe(outputs: List<String>) {
        outputs.forEach { seen.add(it) }
    }

    companion object {
        const val DEFAULT_MAX_DUPLICATE_STEPS = 3
    }
}
