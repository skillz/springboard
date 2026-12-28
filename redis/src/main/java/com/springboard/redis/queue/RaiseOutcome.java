package com.springboard.redis.queue;

/**
 * Result of one bounded {@code raiseDelayedJobs} run.
 *
 * @param raised          how many jobs moved from {@code delayed} to {@code waiting}
 * @param nextTermMillis  absolute time of the next delayed job, or {@code -1} if there is none
 * @param morePending     {@code true} when the per-run cap was reached and jobs are still due, so
 *                        the caller should re-invoke immediately rather than arming a timer
 */
record RaiseOutcome(long raised, long nextTermMillis, boolean morePending) {
}
