package local.ambience;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** HTTP controller tests: real MVC binding and validation, isolated persistence. */
class TranscriptionControllerTest {
  TranscriptionDao dao;
  MockMvc mvc;

  /** Creates a standalone MVC stack with deliberately small input boundaries. */
  @BeforeEach
  void setup() {
    dao = mock(TranscriptionDao.class);
    var settings = mock(ApplicationSettings.class);
    when(settings.maxUserIdLength()).thenReturn(4);
    when(settings.maxChunksPerJob()).thenReturn(2);
    when(settings.maxAudioPathLength()).thenReturn(10);
    when(settings.maxPageSize()).thenReturn(200);
    mvc =
        MockMvcBuilders.standaloneSetup(new TranscriptionController(dao, settings))
            .addPlaceholderValue("ambience.default-page-size", "50")
            .build();
  }

  /** Accepts exact input boundaries and preserves large numeric IDs as JSON strings. */
  @Test
  void acceptsBoundaryInputAndReturnsLocation() throws Exception {
    when(dao.create("alex", List.of("1234567890", "b"))).thenReturn(Long.MAX_VALUE);
    mvc.perform(
            post("/transcribe")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"userId\":\"alex\",\"audioChunkPaths\":[\"1234567890\",\"b\"]}"))
        .andExpect(status().isAccepted())
        .andExpect(header().string("Location", "/transcript/" + Long.MAX_VALUE))
        .andExpect(jsonPath("$.jobId").value(Long.toString(Long.MAX_VALUE)));
    verify(dao).create("alex", List.of("1234567890", "b"));
  }

  /**
   * Rejects malformed or out-of-bounds input before persistence is called.
   *
   * @param body invalid submission JSON
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"userId\":\"alex\",\"audioChunkPaths\":[\"a\",\"a\"]}",
        "{}",
        "null",
        "{",
        "{\"userId\":\" \",\"audioChunkPaths\":[\"a\"]}",
        "{\"userId\":\"alice\",\"audioChunkPaths\":[\"a\"]}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":null}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":[]}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":[null]}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":[\" \"]}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":[\"12345678901\"]}",
        "{\"userId\":\"alex\",\"audioChunkPaths\":[\"a\",\"b\",\"c\"]}"
      })
  void rejectsInvalidSubmission(String body) throws Exception {
    mvc.perform(post("/transcribe").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isBadRequest());
    verifyNoInteractions(dao);
  }

  /** Distinguishes missing IDs from malformed IDs without returning a successful job. */
  @Test
  void rejectsUnknownAndMalformedIds() throws Exception {
    when(dao.get(42L)).thenReturn(null);
    mvc.perform(get("/transcript/42")).andExpect(status().isNotFound());
    mvc.perform(get("/transcript/not-a-number")).andExpect(status().isBadRequest());
    mvc.perform(get("/transcript/9223372036854775808")).andExpect(status().isBadRequest());
    verify(dao).get(42L);
    verifyNoMoreInteractions(dao);
  }

  /** Returns stored progress and does not convert a failed job into an HTTP failure. */
  @Test
  void returnsFailedJobAsSuccessfulLookup() throws Exception {
    when(dao.get(42L)).thenReturn(Map.of("jobId", "42", "jobStatus", "failed"));
    mvc.perform(get("/transcript/42"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.jobStatus").value("failed"));
  }

  /**
   * Rejects invalid pagination and status filters before querying the database.
   *
   * @param query invalid search query
   */
  @ParameterizedTest
  @ValueSource(strings = {"limit=0", "limit=201", "offset=-1", "jobStatus=invalid", "limit=abc"})
  void rejectsInvalidSearch(String query) throws Exception {
    mvc.perform(get("/transcript/search?" + query)).andExpect(status().isBadRequest());
    verifyNoInteractions(dao);
  }

  /** Binds filters as SQL parameters and applies pagination with stable ordering. */
  @Test
  void searchUsesBoundParametersAndStableOrdering() throws Exception {
    var db = mock(JdbcTemplate.class);
    when(dao.db()).thenReturn(db);
    String sql =
        "SELECT id FROM jobs WHERE 1=1 AND user_id=? AND status=?"
            + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?";
    String user = "alex' OR 1=1 --";
    when(db.queryForList(sql, Long.class, user, "completed", 50, 0)).thenReturn(List.of(2L));
    when(dao.get(2L)).thenReturn(Map.of("jobId", "2", "userId", user));
    mvc.perform(
            get("/transcript/search")
                .param("userId", user)
                .param("jobStatus", "completed")
                .param("limit", "50"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$[0].jobId").value("2"));
    verify(db).queryForList(sql, Long.class, user, "completed", 50, 0);
  }
}
