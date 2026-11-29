package escrowkt

enum class MilestoneState { PENDING, FUNDED, PART_SETTLED, DISPUTED, SETTLED }

enum class Action { FUND, RELEASE, REFUND, DISPUTE, RESOLVE }

/** Raised for any request the milestone's current state does not allow. Maps to HTTP 409. */
class IllegalTransition(val code: String, message: String) : RuntimeException(message)

object Transitions {
    /** State pairs the database trigger also allows. A test compares this set with the table. */
    val edges: Set<Pair<MilestoneState, MilestoneState>> = setOf(
        MilestoneState.PENDING to MilestoneState.FUNDED,
        MilestoneState.FUNDED to MilestoneState.PART_SETTLED,
        MilestoneState.FUNDED to MilestoneState.SETTLED,
        MilestoneState.FUNDED to MilestoneState.DISPUTED,
        MilestoneState.PART_SETTLED to MilestoneState.PART_SETTLED,
        MilestoneState.PART_SETTLED to MilestoneState.SETTLED,
        MilestoneState.PART_SETTLED to MilestoneState.DISPUTED,
        MilestoneState.DISPUTED to MilestoneState.SETTLED,
    )

    /** States an action may start from. */
    fun allowedFrom(action: Action): Set<MilestoneState> = when (action) {
        Action.FUND -> setOf(MilestoneState.PENDING)
        Action.RELEASE, Action.REFUND, Action.DISPUTE -> setOf(MilestoneState.FUNDED, MilestoneState.PART_SETTLED)
        Action.RESOLVE -> setOf(MilestoneState.DISPUTED)
    }

    /** The state after [action], given what is left in escrow once it has been applied. */
    fun next(from: MilestoneState, action: Action, remainingAfter: Long = 0): MilestoneState {
        refuseIfNotAllowed(from, action)
        val to = when (action) {
            Action.FUND -> MilestoneState.FUNDED
            Action.DISPUTE -> MilestoneState.DISPUTED
            Action.RESOLVE -> MilestoneState.SETTLED
            Action.RELEASE, Action.REFUND -> if (remainingAfter == 0L) MilestoneState.SETTLED else MilestoneState.PART_SETTLED
        }
        check((from to to) in edges) { "$action takes $from to $to, which is not an edge" }
        return to
    }

    fun refuseIfNotAllowed(from: MilestoneState, action: Action) {
        if (from in allowedFrom(action)) return
        val why = when {
            from == MilestoneState.DISPUTED && (action == Action.RELEASE || action == Action.REFUND) ->
                "DISPUTE_HOLD" to "milestone is frozen by an open dispute; resolve it first"
            from == MilestoneState.SETTLED -> "ALREADY_SETTLED" to "milestone is already settled"
            from == MilestoneState.PENDING -> "NOT_FUNDED" to "milestone has not been funded"
            action == Action.FUND -> "ALREADY_FUNDED" to "milestone is already funded"
            action == Action.RESOLVE -> "NO_OPEN_DISPUTE" to "milestone has no open dispute"
            else -> "ILLEGAL_TRANSITION" to "cannot ${action.name.lowercase()} a milestone in state $from"
        }
        throw IllegalTransition(why.first, why.second)
    }
}
