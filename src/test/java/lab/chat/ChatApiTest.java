package lab.chat;

import static lab.chat.ApiClient.newUser;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;

import lab.TestcontainersConfig;
import lab.inference.FakeModel;

/** Chats, history and context, against a real Postgres. The fake model runs with no delays. */
@SpringBootTest(properties = {"lab.inference.first-token-ms=0", "lab.inference.per-token-ms=0"})
@AutoConfigureMockMvc
@Import(TestcontainersConfig.class)
class ChatApiTest {

    @Autowired
    MockMvc mvc;

    @MockitoSpyBean
    FakeModel model;

    ApiClient api;

    @BeforeEach
    void setUp() {
        api = new ApiClient(mvc);
    }

    @Test
    void theNextPromptCarriesTheWholeChat() throws Exception {
        String user = newUser();
        long chatId = api.createChat(user);
        String firstAnswer = api.sendAndWait(user, chatId, "my name is Daewon");

        api.sendAndWait(user, chatId, "what is my name?");

        ArgumentCaptor<String> prompt = ArgumentCaptor.forClass(String.class);
        verify(model, atLeast(2)).generate(prompt.capture(), anyInt(), any());
        assertThat(prompt.getValue()).isEqualTo("""
                user: my name is Daewon
                assistant: %s
                user: what is my name?""".formatted(firstAnswer));
    }

    @Test
    void historyHasBothTurnsInOrder() throws Exception {
        String user = newUser();
        long chatId = api.createChat(user);
        String answer = api.sendAndWait(user, chatId, "hello there");

        mvc.perform(get("/chats/{id}/messages", chatId).header("X-User-Id", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].role").value("user"))
                .andExpect(jsonPath("$.items[0].content").value("hello there"))
                .andExpect(jsonPath("$.items[1].role").value("assistant"))
                .andExpect(jsonPath("$.items[1].content").value(answer));
    }

    @Test
    void anotherUsersChatIsNotFound() throws Exception {
        long chatId = api.createChat(newUser());
        String stranger = newUser();

        mvc.perform(get("/chats/{id}/messages", chatId).header("X-User-Id", stranger))
                .andExpect(status().isNotFound());
        mvc.perform(post("/chats/{id}/messages", chatId).header("X-User-Id", stranger)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"hi\"}"))
                .andExpect(status().isNotFound());
    }

    @Test
    void chatListIsMostRecentFirstAndPaged() throws Exception {
        String user = newUser();
        long a = api.createChat(user);
        long b = api.createChat(user);
        long c = api.createChat(user);
        api.sendAndWait(user, a, "bring chat a to the top");

        String page1 = mvc.perform(get("/chats?limit=2").header("X-User-Id", user))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].id").value(a))
                .andExpect(jsonPath("$.items[1].id").value(c))
                .andReturn().getResponse().getContentAsString();
        String cursor = JsonPath.read(page1, "$.nextCursor");

        mvc.perform(get("/chats").param("limit", "2").param("cursor", cursor).header("X-User-Id", user))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].id").value(b))
                .andExpect(jsonPath("$.nextCursor").doesNotExist());
    }

    @Test
    void healthIsUp() throws Exception {
        // Render and AWS check this to know the app is up (it needs Postgres).
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }
}
