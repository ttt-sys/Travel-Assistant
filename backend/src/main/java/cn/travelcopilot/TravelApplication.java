package cn.travelcopilot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 多组织差旅开发系统入口。 */
@SpringBootApplication
public class TravelApplication {
    public static void main(String[] args) throws Exception {
        if (args.length == 2
                && (args[0].equals("legacy-export") || args[0].equals("legacy-import"))) {
            LegacyDataTransfer.run(args[0], java.nio.file.Path.of(args[1]));
            return;
        }
        SpringApplication.run(TravelApplication.class, args);
    }
}
