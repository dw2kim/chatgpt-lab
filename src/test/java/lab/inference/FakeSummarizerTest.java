package lab.inference;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.Test;

class FakeSummarizerTest {

    @Test
    void keepsTheStartOfEachPromptAndDropsTheAnswers() {
        String s = new FakeSummarizer().summarize(null,
                List.of("user: my name is Daewon and my favorite number is 42", "assistant: w001 w002"));
        assertThat(s).isEqualTo("my name is Daewon and my ...");
        assertThat(new FakeSummarizer().summarize(s, List.of("user: hi"))).isEqualTo(s + " / hi");
    }
}
