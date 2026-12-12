package runtime;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import state.EventStore;
import state.LocalPostgres;
import state.PostgreSqlEventStore;

public final class Main {
    public static void main(String[] args) {
        if (args.length == 0 || "--help".equals(args[0])) {
            System.out.println("""
                    demo [taskId]                  Run the 90 + 10 rework example
                    create <taskId> <a> <b> [--demo-defect]
                    step <taskId>                  Advance one scheduling or execution step
                    run <taskId>                   Run or resume until stopped
                    show <taskId>                  Replay without executing agents
                    PostgreSQL directory: -Dagent.db=path (default data/postgres)""");
            return;
        }
        try {
            run(args);
        } catch (IOException | SQLException | IllegalArgumentException | IllegalStateException | ArithmeticException error) {
            System.err.println(error.getMessage());
            if (error.getCause() != null) {
                System.err.println(error.getCause().getMessage());
            }
            System.exit(1);
        }
    }

    private static void run(String[] args) throws IOException, SQLException {
        String command = args[0];
        boolean valid = switch (command) {
            case "create" -> args.length == 4 || (args.length == 5 && "--demo-defect".equals(args[4]));
            case "demo" -> args.length <= 2;
            case "step", "run", "show" -> args.length == 2;
            default -> false;
        };
        if (!valid) {
            throw new IllegalArgumentException("Invalid arguments. See --help");
        }
        String taskId = args.length > 1 ? args[1] : UUID.randomUUID().toString();
        var directory = Path.of(System.getProperty("agent.db", "data/postgres"));
        try (var postgres = LocalPostgres.start(directory);
             var connection = postgres.getPostgresDatabase().getConnection()) {
            execute(args, taskId, new PostgreSqlEventStore(connection));
        }
    }

    private static void execute(String[] args, String taskId, EventStore store) {
        var workflow = new SdlcWorkflow(store);
        switch (args[0]) {
            case "demo" -> {
                workflow.create(taskId, 90, 10, true);
                workflow.run(taskId);
            }
            case "create" -> workflow.create(taskId, Integer.parseInt(args[2]), Integer.parseInt(args[3]),
                    args.length == 5);
            case "step" -> workflow.step(taskId);
            case "run" -> workflow.run(taskId);
            case "show" -> { }
            default -> throw new IllegalArgumentException("Unknown command. See --help");
        }
        var state = workflow.load(taskId);
        for (var event : store.getEvents(taskId)) {
            var fields = event.payload();
            if (event.type().negotiationEvent()) {
                var message = fields.path("message");
                System.out.printf("%02d %-22s %-14s %-20s %s%n", event.sequence(), event.type(),
                        message.path("senderAgentId").asText(""), message.path("type").asText(""),
                        fields.path("status").asText());
                continue;
            }
            System.out.printf("%02d %-22s %-14s %-20s %s%n", event.sequence(), event.type(),
                    fields.path("agentName").asText(""), fields.path("action").asText(""),
                    fields.path("detail").asText(fields.path("type").asText(fields.path("reason").asText(""))));
        }
        var snapshot = state.agentState();
        System.out.printf("task=%s status=%s version=%d retryCount=%d currentAgent=%s expected=%s actual=%s%n",
                taskId, snapshot.status(), snapshot.version(), snapshot.retryCount(),
                snapshot.currentAgent() == null ? "-" : snapshot.currentAgent(),
                state.sharedContext().get("expected"), state.sharedContext().get("actual"));
    }
}
