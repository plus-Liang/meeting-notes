package com.meetingnotes.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.meetingnotes.web.ApiExceptionHandler;
import com.meetingnotes.web.ApiTokenFilter;
import com.meetingnotes.web.ModelsController;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * P2-C1 对外契约（HTTP 层）：
 * <ul>
 *   <li>响应/请求键名走全局 SNAKE_CASE（D-041，不写逐字段注解）：
 *       display_name / unavailable_reason / asr_cny / asr_model / audio_seconds…；</li>
 *   <li>{@code price} 的 Map 键是字面量 snake_case（per_audio_hour / in_per_m / out_per_m）；</li>
 *   <li>业务拒绝经 ApiExceptionHandler → 400 {code,message}（INVALID_MODEL / MODEL_UNAVAILABLE）；</li>
 *   <li>两个端点都要 Bearer：无凭据 401、带正确凭据 200（没有匿名豁免面）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class ModelsControllerTest {

    /** 与运行期同款命名策略：全局 SNAKE_CASE。 */
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .build();

    @Mock
    private ModelCatalogReader reader;

    @Test
    void getModelsReturnsSnakeCaseContract() throws Exception {
        MockMvc mvc = mockMvc(true, false);

        mvc.perform(get("/api/v1/models"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.asr.length()").value(2))
                .andExpect(jsonPath("$.llm.length()").value(2))
                .andExpect(jsonPath("$.presets.length()").value(4))
                .andExpect(jsonPath("$.asr[0].display_name").value("本地 faster-whisper-small"))
                .andExpect(jsonPath("$.asr[0].available").value(true))
                .andExpect(jsonPath("$.asr[0].price.per_audio_hour").value(0.01))
                .andExpect(jsonPath("$.asr[1].unavailable_reason").value("未配置云端 ASR"))
                .andExpect(jsonPath("$.llm[0].display_name").value("deepseek-flash"))
                .andExpect(jsonPath("$.llm[0].price.in_per_m").value(0.3))
                .andExpect(jsonPath("$.llm[0].price.out_per_m").value(1.2))
                .andExpect(jsonPath("$.presets[0].asr_model").value("local/faster-whisper-small"))
                .andExpect(jsonPath("$.presets[0].llm_model").value("deepseek/deepseek-flash"))
                .andExpect(content().string(containsString("\"display_name\"")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("\"displayName\""))));
    }

    @Test
    void estimateReturnsFormulaNumbersWithEightDecimals() throws Exception {
        MockMvc mvc = mockMvc(true, false);

        mvc.perform(post("/api/v1/models/estimate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asr_model\":\"local/faster-whisper-small\","
                                + "\"llm_model\":\"deepseek/deepseek-flash\","
                                + "\"audio_seconds\":1800,\"chars\":1200}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.estimated").value(true))
                .andExpect(jsonPath("$.asr_model").value("local/faster-whisper-small"))
                .andExpect(jsonPath("$.llm_model").value("deepseek/deepseek-flash"))
                .andExpect(jsonPath("$.assumption").value("promptTokens=ceil(chars*0.6), "
                        + "completionTokens=ceil(promptTokens*0.5), ASR=audioSeconds/3600*price"))
                .andExpect(content().string(containsString("\"asr_cny\":0.00500000")))
                .andExpect(content().string(containsString("\"llm_cny\":0.00064800")))
                .andExpect(content().string(containsString("\"total_cny\":0.00564800")));
    }

    @Test
    void zeroAmountsUsePlainEightDecimalNotation() throws Exception {
        MockMvc mvc = mockMvc(true, false);

        mvc.perform(post("/api/v1/models/estimate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"audio_seconds\":0,\"chars\":0}"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("\"asr_cny\":0.00000000")))
                .andExpect(content().string(containsString("\"llm_cny\":0.00000000")))
                .andExpect(content().string(containsString("\"total_cny\":0.00000000")))
                .andExpect(content().string(org.hamcrest.Matchers.not(containsString("0E-8"))));
    }

    @Test
    void estimateMapsModelUnavailableTo400WithCode() throws Exception {
        MockMvc mvc = mockMvc(false, false);

        mvc.perform(post("/api/v1/models/estimate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"llm_model\":\"deepseek/deepseek-flash\","
                                + "\"audio_seconds\":60,\"chars\":10}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MODEL_UNAVAILABLE"));
    }

    @Test
    void estimateMapsInvalidModelTo400WithCode() throws Exception {
        MockMvc mvc = mockMvc(true, false);

        mvc.perform(post("/api/v1/models/estimate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"asr_model\":\"deepseek/deepseek-v4-pro\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_MODEL"));
    }

    @Test
    void snakeCaseRequestBindsAndResponseStaysSnakeCase() throws Exception {
        EstimateRequest request = MAPPER.readValue("{\"asr_model\":\"local/faster-whisper-small\","
                + "\"llm_model\":\"deepseek/deepseek-flash\",\"audio_seconds\":1800,\"chars\":1200}",
                EstimateRequest.class);

        assertEquals("local/faster-whisper-small", request.asrModel());
        assertEquals("deepseek/deepseek-flash", request.llmModel());
        assertEquals(1800.0, request.audioSeconds());
        assertEquals(1200L, request.chars());

        String json = MAPPER.writeValueAsString(new EstimateResponse(
                new BigDecimal("0.00500000"), new BigDecimal("0.00064800"), new BigDecimal("0.00564800"),
                true, "assumption", "local/faster-whisper-small", "deepseek/deepseek-flash"));
        assertEquals(true, json.contains("\"asr_cny\":0.00500000"), json);
        assertEquals(true, json.contains("\"total_cny\":0.00564800"), json);
        assertFalse(json.contains("asrCny"), json);
    }

    @Test
    void modelsEndpointsRequireAuthentication() throws Exception {
        // 行为证据（比读 shouldNotFilter 更硬）：同一条请求无 Bearer → 401；带正确 Bearer → 200。
        // 说明两个新端点没在 ApiTokenFilter 里开匿名口子。
        when(reader.loadEnabled()).thenReturn(fourRows());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ModelsController(
                        service(true, false), estimateService(true, false)))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(MAPPER))
                .addFilters(new ApiTokenFilter("test-token", mock(JdbcTemplate.class), MAPPER))
                .build();

        mvc.perform(get("/api/v1/models"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mvc.perform(post("/api/v1/models/estimate")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/v1/models").header("Authorization", "Bearer test-token"))
                .andExpect(status().isOk());
    }

    private ModelCatalogService service(boolean llmEnabled, boolean cloudAsrEnabled) {
        return new ModelCatalogService(reader, new ModelAvailability(llmEnabled, cloudAsrEnabled));
    }

    private ModelEstimateService estimateService(boolean llmEnabled, boolean cloudAsrEnabled) {
        return new ModelEstimateService(reader, new ModelAvailability(llmEnabled, cloudAsrEnabled));
    }

    private MockMvc mockMvc(boolean llmEnabled, boolean cloudAsrEnabled) {
        when(reader.loadEnabled()).thenReturn(fourRows());
        return MockMvcBuilders.standaloneSetup(new ModelsController(
                        service(llmEnabled, cloudAsrEnabled), estimateService(llmEnabled, cloudAsrEnabled)))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(MAPPER))
                .build();
    }

    private static List<ModelRow> fourRows() {
        return List.of(
                new ModelRow(1, "local", "faster-whisper-small", "asr", new BigDecimal("0.01"), null, null,
                        "CNY", Map.of("language", "zh", "offline", true)),
                new ModelRow(2, "deepseek", "asr", "asr", new BigDecimal("0.83"), null, null,
                        "CNY", Map.of("offline", false)),
                new ModelRow(3, "deepseek", "deepseek-flash", "llm", null,
                        new BigDecimal("0.3"), new BigDecimal("1.2"), "CNY", Map.of()),
                new ModelRow(4, "deepseek", "deepseek-v4-pro", "llm", null,
                        new BigDecimal("1.32"), new BigDecimal("3.96"), "CNY", Map.of()));
    }
}
