package lab.chat;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import jakarta.servlet.http.HttpServletResponse;

/**
 * Step 4: follow a run's tokens with Server-Sent Events (ADR-0004).
 * Step 5: resume after a dropped connection, on any instance, with {@code Last-Event-ID}.
 * Step 9: stop a run.
 */
@RestController
class RunController {

    private final RunService runs;
    private final RunStore store;
    private final TokenChannel channel;

    RunController(RunService runs, RunStore store, TokenChannel channel) {
        this.runs = runs;
        this.store = store;
        this.channel = channel;
    }

    /**
     * One HTTP response, held open. Each token is written the moment it arrives, as
     * "id: 7\ndata: w007\n\n". At the end: "event: done".
     *
     * <p>Step 5: a browser that lost the connection reconnects by itself and sends the last id
     * it saw in the {@code Last-Event-ID} header. We continue after that token. With the Redis
     * Stream nothing is missed; with Pub/Sub, whatever was sent in between is gone.
     *
     * <p>{@code dropAfterMs} is for the lab only: end this response after about that many ms, as
     * if the connection dropped (a deploy, a load balancer, a train tunnel). The client must
     * reconnect to get the rest.
     */
    @GetMapping("/runs/{runId}/stream")
    void stream(@RequestHeader("X-User-Id") String userId, @PathVariable long runId,
                @RequestHeader(value = "Last-Event-ID", defaultValue = "0") int lastEventId,
                @RequestParam(required = false) Long dropAfterMs,
                HttpServletResponse response) throws IOException, InterruptedException {
        Run run = runs.requireRun(runId, userId);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        PrintWriter out = response.getWriter();
        int sent = Math.max(0, lastEventId);
        long dropAt = dropAfterMs == null ? Long.MAX_VALUE : System.currentTimeMillis() + dropAfterMs;

        if (ended(run.status())) { // finished before we came: the answer is in Postgres
            fromPostgres(out, run, sent);
            return;
        }
        try (TokenChannel.Reader reader = channel.reader(runId, sent)) {
            while (System.currentTimeMillis() < dropAt) {
                List<TokenChannel.Event> events = reader.next(); // waits up to 1 s
                if (events.isEmpty()) {
                    // Nothing for a second: still waiting for a GPU slot, or did the run end
                    // without us hearing it (Pub/Sub can miss the end too)? Ask Postgres.
                    Run now = runs.requireRun(runId, userId);
                    if (ended(now.status())) {
                        fromPostgres(out, now, sent);
                        return;
                    }
                    continue;
                }
                for (TokenChannel.Event e : events) {
                    if (e.isEnd()) {
                        out.write("event: " + e.end() + "\ndata: \n\n");
                        out.flush();
                        return;
                    }
                    out.write("id: " + e.seq() + "\ndata: " + e.token() + "\n\n");
                    sent = e.seq();
                }
                out.flush(); // nothing reaches the browser (not even the headers) until this
            }
        }
    }

    /** Step 9: stop the run. 202: asked; the stream ends with "event: cancelled". 409: it already ended. */
    @PostMapping("/runs/{runId}/cancel")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Cancelled cancel(@RequestHeader("X-User-Id") String userId, @PathVariable long runId) {
        return new Cancelled(runId, runs.cancel(userId, runId));
    }

    /** {"runId":1,"status":"cancelling"}: a record keeps the fields in this order. */
    record Cancelled(long runId, String status) {
    }

    private static boolean ended(String status) {
        return status.equals("done") || status.equals("failed") || status.equals("cancelled");
    }

    /**
     * The saved answer, from token {@code after + 1} on (Postgres is the record). Step 9: a
     * cancelled run may have a short answer too (what was made before the stop), or none.
     */
    private void fromPostgres(PrintWriter out, Run run, int after) {
        store.answerOf(run.id()).ifPresent(answer -> {
            String[] words = answer.content().split(" ");
            for (int i = after; i < words.length; i++) {
                out.write("id: " + (i + 1) + "\ndata: " + words[i] + "\n\n");
            }
        });
        out.write("event: " + run.status() + "\ndata: \n\n");
        out.flush();
    }
}
