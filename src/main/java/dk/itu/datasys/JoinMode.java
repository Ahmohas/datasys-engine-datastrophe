package dk.itu.datasys;

/** How the planner orders joins; chosen on the command line with {@code -j}. */
public enum JoinMode {

    /** Greedy, smallest estimated intermediate result first; the smaller input builds. */
    OPTIMIZED,

    /** Week 10's plan: left-deep in FROM-list order, the joined-so-far side builds. */
    SYNTAX;

    /** Parses {@code optimized} or {@code syntax}. */
    static JoinMode parse(String text) {
        return switch (text) {
            case "optimized" -> OPTIMIZED;
            case "syntax" -> SYNTAX;
            default -> throw new IllegalArgumentException(
                    "Unknown join mode: " + text + " (expected optimized or syntax)");
        };
    }

    String label() {
        return name().toLowerCase();
    }
}
