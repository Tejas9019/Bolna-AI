package com.bolna.ai.voicejobs;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration(proxyBeanMethods = false)
@Profile("mysql")
@ConditionalOnProperty(name = {"bolna.twilio.enabled", "bolna.callbacks.enabled", "bolna.aws.jobs.enabled",
        "bolna.aws.worker.enabled"},
        havingValue = "true")
class VoiceJobAwsConfiguration {
    @Bean
    SqsClient voiceSqs(@Value("${bolna.aws.jobs.region}") String region) {
        return SqsClient.builder().region(Region.of(region)).overrideConfiguration(timeouts()).build();
    }

    @Bean
    SnsClient voiceSns(@Value("${bolna.aws.jobs.region}") String region) {
        return SnsClient.builder().region(Region.of(region)).overrideConfiguration(timeouts()).build();
    }

    @Bean
    ThreadPoolTaskScheduler voiceAwsScheduler() {
        var scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(3);
        scheduler.setThreadNamePrefix("voice-aws-");
        return scheduler;
    }

    // SQS long-polls for up to ten seconds.
    private static ClientOverrideConfiguration timeouts() {
        return ClientOverrideConfiguration.builder()
                .apiCallAttemptTimeout(Duration.ofSeconds(15))
                .apiCallTimeout(Duration.ofSeconds(25)).build();
    }
}
