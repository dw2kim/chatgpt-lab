package lab.inference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.Test;

/** The fake model's rules, without Spring or a database. */
class FakeModelTest {

    @Test
    void samePromptGivesSameNumberedAnswer() {
        FakeModel model = new FakeModel(1, 0, 0, 10, 4096);
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();

        model.generate("hello there", 200, first::add);
        model.generate("hello there", 200, second::add);

        assertThat(first).isEqualTo(second).hasSize(FakeModel.answerLength("hello there"));
        for (int i = 0; i < first.size(); i++) {
            assertThat(first.get(i)).isEqualTo("w%03d".formatted(i + 1)); // in order, no gaps
        }
    }

    @Test
    void textWordsAreTheSameForTheSamePromptAndStartASentence() {
        FakeModel model = new FakeModel(1, 0, 0, 10, 4096, "text");
        List<String> first = new ArrayList<>();
        List<String> second = new ArrayList<>();

        model.generate("hello there", 200, first::add);
        model.generate("hello there", 200, second::add);

        assertThat(first).isEqualTo(second).hasSize(FakeModel.answerLength("hello there"));
        assertThat(first).allMatch(t -> !t.isBlank() && !t.contains(" ")); // one token = one word
        assertThat(first.getFirst()).matches("[A-Z].*");
        assertThat(String.join(" ", FakeModel.TEXT)).contains(String.join(" ", first.subList(0, 10)));
    }

    @Test
    void refusesAnUnknownWordsSetting() {
        assertThatThrownBy(() -> new FakeModel(1, 0, 0, 10, 4096, "emoji"))
                .hasMessage("lab.inference.words must be numbered or text, not emoji");
    }

    @Test
    void maxTokensCutsTheAnswer() {
        List<String> tokens = new ArrayList<>();
        new FakeModel(1, 0, 0, 10, 4096).generate("hello there", 5, tokens::add);
        assertThat(tokens).containsExactly("w001", "w002", "w003", "w004", "w005");
    }

    @Test
    void withOneSlotTheSecondCallerWaitsForTheFirst() throws Exception {
        FakeModel model = new FakeModel(1, 0, 1, 10, 4096); // 1 slot, 1 ms per token
        List<String> events = Collections.synchronizedList(new ArrayList<>());

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String caller : List.of("A", "B")) {
                pool.submit(() -> model.generate(caller, 20,
                        token -> events.add(caller + token)));
            }
        } // waits for both

        // No interleaving: one caller's tokens all come before the other's.
        String firstCaller = events.getFirst().substring(0, 1);
        int switchAt = 0;
        while (events.get(switchAt).startsWith(firstCaller)) {
            switchAt++;
        }
        assertThat(events.subList(switchAt, events.size()))
                .noneMatch(e -> e.startsWith(firstCaller));
    }

    @Test
    void countsBusySlotsAndWaitingCallers() throws Exception {
        FakeModel model = new FakeModel(2, 0, 20, 10, 4096); // 2 slots, 20 ms per token
        assertThat(model.busy()).isZero();

        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 5; i++) {
                String prompt = "caller " + i;
                pool.submit(() -> model.generate(prompt, 20, token -> { }));
            }
            Thread.sleep(100); // all 5 have arrived; each needs ~380 ms
            assertThat(model.busy()).isEqualTo(2);
            assertThat(model.waiting()).isEqualTo(3);
        }
        assertThat(model.busy()).isZero();
        assertThat(model.waiting()).isZero();
    }

    @Test
    void refusesAPromptLongerThanItsContextWindow() {
        FakeModel model = new FakeModel(1, 0, 0, 10, 3);
        assertThatThrownBy(() -> model.generate("one two three four", 5, t -> { }))
                .hasMessage("prompt has 4 tokens, the context window is 3");
    }
}
