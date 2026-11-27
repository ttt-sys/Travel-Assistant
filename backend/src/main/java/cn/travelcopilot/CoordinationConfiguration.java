package cn.travelcopilot;

import org.springframework.context.annotation.*;

import java.time.Clock;

/** 协作时间边界可在测试替换，不依赖请求端时钟。 */
@Configuration
public class CoordinationConfiguration {
    @Bean("coordinationClock")
    public Clock coordinationClock() {
        return Clock.systemUTC();
    }
}
