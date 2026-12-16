package com.bolna.ai.telephony;

import com.bolna.ai.repository.CallbackRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessResourceFailureException;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VoiceQueueTests {
    private static final String SID = "CA00000000000000000000000000000001";
    private final SharedCallSlots slots = mock(SharedCallSlots.class);
    private VoiceQueue queue;

    @BeforeEach
    void queueWithVoicemail() {
        var beans = new StaticListableBeanFactory();
        beans.addBean("callbackRepository", mock(CallbackRepository.class));
        var requests = new TwilioRequests(URI.create("https://voice.example.com"), "test-token");
        queue = new VoiceQueue(requests, slots, beans.getBeanProvider(CallbackRepository.class), 120);
    }

    @Test
    void onlyTheQueueHeadCanReserveAndOpenTheMediaSocket() {
        assertThat(queue.enter(true, false)).contains("<Enqueue", "/connect/record").doesNotContain("<Stream");
        assertThat(queue.waitForSlot(SID, 2, 5, false)).contains("<Gather").doesNotContain("<Leave");
        verifyNoInteractions(slots);

        when(slots.reserve(SID)).thenReturn(false, true);
        assertThat(queue.waitForSlot(SID, 1, 6, false)).contains("<Gather").doesNotContain("<Leave");
        assertThat(queue.waitForSlot(SID, 1, 12, false)).contains("<Leave/>");
        when(slots.reserved(SID)).thenReturn(true);
        assertThat(queue.connect(SID, "record"))
                .contains("<Connect>", "<Start><Recording", "/admission/finished");
    }

    @Test
    void callersCanLeaveByChoiceOrTimeoutAndReachVoicemail() {
        assertThat(queue.waitForSlot(SID, 1, 120, false)).contains("<Leave/>");
        assertThat(queue.waitForSlot(SID, 4, 6, true)).contains("<Leave/>");
        verifyNoInteractions(slots);
        assertThat(queue.connect(SID, "plain")).contains("/follow-up/voicemail").doesNotContain("<Stream");
    }

    @Test
    void redisFailureUsesOverflowAndAnAnsweredCallFinishesWithoutVoicemail() {
        when(slots.reserve(SID)).thenThrow(new DataAccessResourceFailureException("Redis unavailable"));
        when(slots.reserved(SID)).thenThrow(new DataAccessResourceFailureException("Redis unavailable"));
        assertThat(queue.waitForSlot(SID, 1, 10, false)).contains("<Leave/>");
        assertThat(queue.connect(SID, "plain")).contains("/follow-up/voicemail");
        when(slots.wasReady(SID)).thenReturn(true);
        assertThat(queue.finished(SID)).isEqualTo("<Response><Hangup/></Response>");
    }
}
