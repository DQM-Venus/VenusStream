package com.venus.stream;

import com.venus.stream.media.DatabaseBackups;
import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * VenusStream 服务端启动入口，提供两种互斥的启动模式：数据库恢复（命令行工具）与正常启动 Spring Boot 服务。
 *
 * <p>在整体架构中处于最外层：{@code @SpringBootApplication} 开启组件扫描与自动配置，
 * {@code @EnableConfigurationProperties(VenusProperties.class)} 把 venus 前缀的配置绑定为可注入的配置对象，
 * 供 MediaDatabase、DatabaseBackups、MediaProbe 等组件使用；本类自身不承载业务逻辑。
 *
 * <p>之所以把「恢复数据库」做成不启动 Spring 容器的独立分支，是因为恢复会用备份替换 venusstream.sqlite：
 * 一旦容器启动，MediaDatabase.databaseLock 会持有 database.lock 文件锁、创建 DataSource 并启动每小时备份调度，
 * 此时覆盖数据库文件会与在途写入冲突。恢复分支只调用静态方法 DatabaseBackups.restore，不创建任何 Bean、不占用文件锁。
 *
 * <p>约束：恢复要求当前没有其它 VenusStream 进程运行（restore 内部会再次尝试获取同一把文件锁）；
 * 恢复成功或失败后都直接结束进程，绝不顺带启动 Web 服务，避免刚恢复的库又被旧连接访问的不一致状态。
 */
@SpringBootApplication
@EnableConfigurationProperties(VenusProperties.class)
public class VenusStreamApplication {

    /**
     * 程序入口：按首个启动参数分派到恢复模式或正常服务模式，两种模式互斥且都不会同时执行。
     *
     * @param args 命令行参数。仅当 {@code args[0]} 恰为 "--restore-db" 时进入恢复模式，此时要求长度为 3：
     *             {@code args[1]} 为数据目录（其下的 venusstream.sqlite 会被替换）、{@code args[2]} 为备份 .sqlite 文件路径；
     *             其余情况（含无参数）整组参数原样交给 SpringApplication 作为 Spring Boot 启动参数。
     *             注意只识别 args[0]，把 "--restore-db" 放在其它位置不会触发恢复。
     *             恢复失败时仅向标准错误输出简短原因并以非零码退出，正常启动的异常则交由 Spring Boot 默认处理。
     */
    public static void main(String[] args) {
        // 恢复模式与正常启动严格互斥：只要首个参数是 --restore-db，就完全跳过下面的 SpringApplication.run，
        // 从而不创建 DataSource、不占用 database.lock、不启动备份调度，保证替换数据库文件时没有在途连接。
        if (args.length > 0 && "--restore-db".equals(args[0])) {
            try {
                // 恢复需要恰好三个参数；参数不全时立即失败，避免把缺失的路径传给 Path.of 或误把目录当成备份文件。
                if (args.length != 3) throw new IllegalArgumentException("请提供数据目录和备份文件。");
                // args[1] 是数据目录，args[2] 是备份文件；restore 内部会复制并校验备份、生成 before-restore 快照、
                // 执行 WAL 检查点确认无人在用，最后以原子移动替换现有数据库文件。
                DatabaseBackups.restore(Path.of(args[1]), Path.of(args[2]));
                System.out.println("数据库已恢复，可以启动 VenusStream。");
            } catch (Exception exception) {
                // 恢复过程中任何异常都视为不可继续：只向标准错误输出简短原因并以非零码退出，
                // 不打印堆栈刷屏，也不降级为「带病启动服务」。
                System.err.println("恢复失败：" + exception.getMessage());
                System.exit(1);
            }
            // 恢复分支到此终止；缺少这条 return 会误入下面的 SpringApplication.run，在刚恢复的库上启动服务。
            return;
        }
        // 正常启动分支：args 原样透传（可包含 --venus.media-root 等覆盖项），由容器完成配置绑定、
        // 文件锁获取、SQLite 逐级迁移与定时备份调度；此处不捕获异常，交给 Spring Boot 的默认失败处理。
        SpringApplication.run(VenusStreamApplication.class, args);
    }
}
