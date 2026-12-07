package moe.kiwi.thinkos.testing

import java.util.Random

/**
 * Zero-dependency deterministic property-based testing and shrinking harness for JVM unit tests.
 * Seeds are fixed per property so failures are 100% reproducible offline without external artifacts.
 */
object Prop {
    const val DEFAULT_TRIALS = 250

    fun forAll(
        name: String,
        trials: Int = DEFAULT_TRIALS,
        seed: Long = name.hashCode().toLong() * 31L - 0x61C8864680B583EBL,
        check: (Random, Int) -> Unit,
    ) {
        val rng = Random(seed)
        for (trial in 0 until trials) {
            try {
                check(rng, trial)
            } catch (error: AssertionError) {
                throw AssertionError("Property '$name' failed on trial $trial (seed=$seed): ${error.message}", error)
            } catch (error: Throwable) {
                throw AssertionError("Property '$name' threw ${error::class.java.simpleName} on trial $trial (seed=$seed): ${error.message}", error)
            }
        }
    }

    /** Shrinks a failing sequence of actions to a minimal counterexample using greedy delta debugging. */
    fun <A> shrinkSequence(actions: List<A>, fails: (List<A>) -> Boolean): List<A> {
        var best = actions
        var improved = true
        while (improved && best.size > 1) {
            improved = false
            // Try halving / removing chunks first, then single elements.
            var chunk = best.size / 2
            while (chunk >= 1 && !improved) {
                var i = 0
                while (i + chunk <= best.size) {
                    val candidate = best.subList(0, i) + best.subList(i + chunk, best.size)
                    if (candidate.isNotEmpty() && fails(candidate)) {
                        best = candidate
                        improved = true
                        break
                    }
                    i += chunk
                }
                chunk /= 2
            }
        }
        return best
    }

    /**
     * Bounded BFS state-space model checker: explores all reachable abstract states up to [maxStates]
     * and returns the shortest counterexample trace if [invariant] ever returns a non-null violation.
     */
    fun <S, A> modelCheck(
        initial: S,
        actions: (S) -> Iterable<A>,
        step: (S, A) -> S,
        invariant: (S) -> String?,
        maxStates: Int = 50_000,
    ): ModelCheckResult<S, A> {
        val initialError = invariant(initial)
        if (initialError != null) return ModelCheckResult.Counterexample(emptyList(), initial, initialError, 1)
        val visited = HashSet<S>()
        val queue = ArrayDeque<Pair<S, List<A>>>()
        visited.add(initial)
        queue.addLast(initial to emptyList())
        while (queue.isNotEmpty() && visited.size < maxStates) {
            val (state, trace) = queue.removeFirst()
            for (action in actions(state)) {
                val next = step(state, action)
                val error = invariant(next)
                if (error != null) {
                    return ModelCheckResult.Counterexample(trace + action, next, error, visited.size)
                }
                if (visited.add(next)) {
                    queue.addLast(next to (trace + action))
                }
            }
        }
        return ModelCheckResult.Proved(visited.size, exhaustive = queue.isEmpty())
    }

    sealed class ModelCheckResult<S, A> {
        data class Proved<S, A>(val statesExplored: Int, val exhaustive: Boolean) : ModelCheckResult<S, A>()
        data class Counterexample<S, A>(
            val trace: List<A>,
            val state: S,
            val violation: String,
            val statesExplored: Int,
        ) : ModelCheckResult<S, A>()
    }
}
