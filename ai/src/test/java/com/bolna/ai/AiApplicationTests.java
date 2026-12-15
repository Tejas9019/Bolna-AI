package com.bolna.ai;

import com.bolna.ai.model.Delivery;
import com.bolna.ai.service.OpenAiAudio;
import com.bolna.ai.service.ReplyService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import reactor.core.publisher.Flux;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test-key",
        "spring.security.user.password=test-password"
})
@AutoConfigureMockMvc
class AiApplicationTests {
    @Autowired
    private MockMvc http;

    @MockitoSpyBean
    private ReplyService replies;

    @MockitoSpyBean
    private OpenAiAudio audio;

    @Test
    void authenticatedCallerReceivesTextDeltasOverHttp() throws Exception {
        doReturn(Flux.just("I", "'ll be brief.")).when(replies).stream("I'm driving.");
        var inProgress = http.perform(post("/api/turns/reply")
                        .header("Authorization", "Basic Ym9sbmE6dGVzdC1wYXNzd29yZA==")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM)
                        .content("{\"transcript\":\"I'm driving.\"}"))
                .andExpect(request().asyncStarted())
                .andReturn();

        http.perform(asyncDispatch(inProgress))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("data:{\"text\":\"I\"}")))
                .andExpect(content().string(containsString("data:{\"text\":\"'ll be brief.\"}")));
    }

    @Test
    void recordingFlowsThroughTranscriptionReplyAndSpeechSynthesis() throws Exception {
        byte[] wave = {82, 73, 70, 70};
        doReturn("Please make it quick.").when(audio).transcribe(any());
        doReturn("Of course.").when(replies).reply("Please make it quick.");
        doReturn(wave).when(audio).speak("Of course.", Delivery.BRISK);

        http.perform(multipart("/api/turns/voice")
                        .file(new MockMultipartFile("audio", "caller.wav", "audio/wav", new byte[]{1}))
                        .header("Authorization", "Basic Ym9sbmE6dGVzdC1wYXNzd29yZA=="))
                .andExpect(status().isOk())
                .andExpect(content().contentType("audio/wav"))
                .andExpect(content().bytes(wave));
    }
}
