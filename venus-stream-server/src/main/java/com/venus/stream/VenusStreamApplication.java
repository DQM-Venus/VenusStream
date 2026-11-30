package com.venus.stream;

import com.venus.stream.media.DatabaseBackups;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(VenusProperties.class)
public class VenusStreamApplication {

    public static void main(String[] args) {
        if (args.length > 0 && "--restore-db".equals(args[0])) {
            try {
                if (args.length != 3) throw new IllegalArgumentException("请提供数据目录和备份文件。");
                DatabaseBackups.restore(Path.of(args[1]), Path.of(args[2]));
                System.out.println("数据库已恢复，可以启动 VenusStream。");
            } catch (Exception exception) {
                System.err.println("恢复失败：" + exception.getMessage());
                System.exit(1);
            }
            return;
        }
        SpringApplication.run(VenusStreamApplication.class, args);
    }
}
