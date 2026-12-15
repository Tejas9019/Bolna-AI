package com.bolna.ai.service;

import java.util.List;

import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.Message;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

@Service
public class ReplyService {
    private final ChatClient client;

    ReplyService(ChatClient.Builder builder, @Value("${bolna.agent.prompt}") String prompt) {
        this.client = builder.defaultSystem(prompt).build();
    }

    public Flux<String> stream(String transcript) {
        return client.prompt().user(transcript).stream().content();
    }

    public Flux<String> stream(List<Message> conversation) {
        return client.prompt().messages(conversation).stream().content();
    }

    public String reply(String transcript) {
        return client.prompt().user(transcript).call().content();
    }
}
