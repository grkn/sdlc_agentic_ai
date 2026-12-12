package agents;

/** The executable strategies available in the deterministic two-item exercise. */
enum Calculation {
    ADD_EXACT, FIRST_ONLY;

    int total(int first, int second) {
        return switch (this) {
            case ADD_EXACT -> Math.addExact(first, second);
            case FIRST_ONLY -> first;
        };
    }
}
