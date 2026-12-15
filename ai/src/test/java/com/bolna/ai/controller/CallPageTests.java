package com.bolna.ai.controller;

import java.io.ByteArrayInputStream;
import javax.imageio.ImageIO;

import com.bolna.ai.service.VoiceTurnService;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.oidcLogin;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ActiveProfiles("test")
@SpringBootTest(properties = {
        "spring.ai.openai.api-key=test-key",
        "spring.security.user.password=test-password",
        "bolna.call-page.public-origin=https://voice.example.com",
        "bolna.call-page.phone-number=+12025550107",
        "bolna.call-page.browser-voice-enabled=true",
        "bolna.call-page.turns-per-minute=1"
})
@AutoConfigureMockMvc
class CallPageTests {
    @Autowired
    private MockMvc http;

    @MockitoBean
    private VoiceTurnService voice;

    @Test
    void callPageRequiresSignInAndQrUsesTheConfiguredShareUrl() throws Exception {
        http.perform(get("/call"))
                .andExpect(status().is3xxRedirection());
        http.perform(get("/login"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_HTML))
                .andExpect(content().string(containsString("data-screen=\"login\"")));
        http.perform(get("/ui/app.js"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("tel:")));
        http.perform(get("/call/config")).andExpect(status().isUnauthorized());
        http.perform(get("/call").with(oidcLogin()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-csrf-token=")));
        http.perform(get("/call/config").with(oidcLogin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.url").value("https://voice.example.com/call"))
                .andExpect(jsonPath("$.phoneNumber").value("+12025550107"));
        var result = http.perform(get("/call/qr.png").with(oidcLogin()))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_PNG))
                .andReturn();
        var image = ImageIO.read(new ByteArrayInputStream(result.getResponse().getContentAsByteArray()));
        int width = image.getWidth();
        int height = image.getHeight();
        int[] rgb = image.getRGB(0, 0, width, height, null, 0, width);
        var qr = new BinaryBitmap(new HybridBinarizer(new RGBLuminanceSource(width, height, rgb)));
        assertThat(new QRCodeReader().decode(qr).getText()).isEqualTo("https://voice.example.com/call");
    }

    @Test
    void recordedTurnReturnsAudioAndEnforcesThePublicVoiceBudget() throws Exception {
        byte[] wave = {82, 73, 70, 70};
        when(voice.render(any(org.springframework.core.io.Resource.class))).thenReturn(wave);
        var recording = new MockMultipartFile("audio", "message.webm", "audio/webm", new byte[]{1});
        http.perform(multipart("/call/voice").file(recording).with(csrf().asHeader()))
                .andExpect(status().isUnauthorized());
        http.perform(multipart("/call/voice").file(recording).with(oidcLogin()))
                .andExpect(status().isForbidden());
        http.perform(multipart("/call/voice").file(recording).with(oidcLogin()).with(csrf().asHeader()))
                .andExpect(status().isOk())
                .andExpect(content().contentType("audio/wav"))
                .andExpect(content().bytes(wave));
        http.perform(multipart("/call/voice").file(recording).with(oidcLogin()).with(csrf().asHeader()))
                .andExpect(status().isTooManyRequests());
    }
}
