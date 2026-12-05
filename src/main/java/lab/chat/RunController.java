package lab.chat;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletResponse;

/**
 * Step 4: two ways for the browser to follow a run's tokens. Both read the same TokenBuffer;
 * only the transport differs (docs/design/05-deep-dives.md section 1).
 */
@RestController
class RunController {

    private final RunService runs;
    private final RunStore store;
    private final TokenBuffer buffer;

    RunController(RunService runs, RunStore store, TokenBuffer buffer) {
        this.runs = runs;
        this.store = store;
        this.buffer = buffer;
    }

    /**
     * Server-Sent Events: one HTTP response, held open. Each token is written the moment it
     * exists, as "id: 7\ndata: w007\n\n". At the end: "event: done". Plain blocking code: it
     * runs on a virtual thread, so a waiting connection costs almost nothing.
     */
    @GetMapping("/runs/{runId}/stream")
    void stream(@RequestHeader("X-User-Id") String userId, @PathVariable long runId,
                HttpServletResponse response) throws IOException, InterruptedException {
        runs.requireRun(runId, userId);
        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        PrintWriter out = response.getWriter();

        int sent = 0;
        while (true) {
            TokenBuffer.Slice slice = buffer.await(runId, sent);
            if (slice == null) {
                slice = fromPostgres(runId, userId, sent);
            }
            for (String token : slice.tokens()) {
                sent++;
                out.write("id: " + sent + "\ndata: " + token + "\n\n");
            }
            if (slice.ended()) {
                out.write("event: " + slice.endStatus() + "\ndata: \n\n");
                out.flush();
                return;
            }
            out.flush(); // nothing reaches the browser (not even the headers) until this
        }
    }

    record Poll(List<String> tokens, int next, String status) {
    }

    /**
     * Polling: "anything new after token N?" Answers at once with what is there (often nothing
     * yet). The client asks again every few hundred ms. Every poll is a full HTTP request and an
     * ownership check in Postgres.
     */
    @GetMapping("/runs/{runId}/tokens")
    Poll poll(@RequestHeader("X-User-Id") String userId, @PathVariable long runId,
              @RequestParam(defaultValue = "0") int after) {
        runs.requireRun(runId, userId);
        TokenBuffer.Slice slice = buffer.read(runId, after);
        if (slice == null) {
            slice = fromPostgres(runId, userId, after);
        }
        return new Poll(slice.tokens(), after + slice.tokens().size(),
                slice.ended() ? slice.endStatus() : "running");
    }

    /**
     * The run is not in memory any more: it ended over 60 s ago, so its answer is in Postgres.
     * If it never ended (the app restarted mid-answer), the live tokens are lost: step 5.
     */
    private TokenBuffer.Slice fromPostgres(long runId, String userId, int after) {
        Run run = runs.requireRun(runId, userId);
        return switch (run.status()) {
            case "done" -> {
                String[] words = store.answerOf(runId).orElseThrow().content().split(" ");
                List<String> all = Arrays.asList(words);
                yield new TokenBuffer.Slice(all.subList(Math.min(after, all.size()), all.size()), "done");
            }
            case "failed" -> new TokenBuffer.Slice(List.of(), "failed");
            default -> throw new ResponseStatusException(HttpStatus.GONE,
                    "run " + runId + " is " + run.status() + " but its live tokens are gone");
        };
    }
}
