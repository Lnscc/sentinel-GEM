import com.example.globalnewsenginev1.GlobalNewsEngineV1Application;
import com.example.globalnewsenginev1.retention.RetentionWindow;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;

/** Test-only entry point: use the same fixed clock as the isolated storage replay. */
public class RetentionApiProbeApplication {
    private static Instant now;

    public static void main(String[] args) {
        now = Instant.parse(args[0]);
        SpringApplication.run(new Class<?>[]{GlobalNewsEngineV1Application.class, FixedClock.class},
                Arrays.copyOfRange(args, 1, args.length));
    }

    @Configuration(proxyBeanMethods = false)
    static class FixedClock {
        @Bean
        @Primary
        RetentionWindow probeRetentionWindow() {
            return new RetentionWindow(Clock.fixed(now, ZoneOffset.UTC));
        }
    }
}
