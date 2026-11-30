package com.venus.stream;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * VenusStream 的外部配置模型，把配置文件与命令行中的 venus 前缀配置项聚合成一个不可变对象。
 *
 * <p>架构位置：由启动类上的 EnableConfigurationProperties(VenusProperties.class) 注册，Spring Boot 通过
 * 构造函数绑定（constructor binding）为 record 的每个组件赋值，随后注入 MediaDatabase（数据源/迁移）、
 * DatabaseBackups（备份目录）、MediaProbe（ffprobe 路径与超时）、LibraryScan 与 MediaController（示例模式）
 * 等几乎全部业务组件，是全局共享的只读配置入口。
 *
 * <p>之所以用 record 而非可变 JavaBean：配置在启动后不应被改写，不可变对象可被任意组件安全共享，
 * 且紧凑构造器能在绑定完成的瞬间统一拦截非法取值，让错误在启动阶段暴露而不是等到首次探测才失败。
 *
 * @param mediaRoot 媒体文件资源库根目录，扫描与播放都以此为依据，切换资源库流程中作为「新目录」传入；可为 null。
 * @param dataDir 服务数据目录，存放 venusstream.sqlite、database.lock、backups/ 及探测临时文件；
 *                使用前会被 toAbsolutePath().normalize() 处理。
 * @param ffprobe ffprobe 可执行文件的路径或命令名，由 MediaProbe 组装进程参数；为 null 时探测无法进行。
 * @param probeTimeout 单次 ffprobe 进程的最长等待时间，单位由 Duration 字面量给出（如 30s），
 *                     内部以 toMillis() 传给 Process.waitFor；必须严格大于零，为零或负值时紧凑构造器直接抛异常。
 * @param samplePath 单文件示例模式的样本文件路径；非 null 且非空白即进入示例模式（见 sampleMode）；可为 null。
 * @param ffmpeg ffmpeg 可执行文件的路径或命令名，供转码等使用；可为 null。
 * @param lanHttp 是否允许局域网 HTTP 访问；原始 boolean，默认 false，无空值语义。
 * @param libraryChangeId 一次「切换资源库」请求的唯一标识（UUID）。LibraryRootChange.apply 把处理过的 id
 *                        记入 library_root_change 表并据此跳过重复请求，是切换流程的幂等键；为 null 表示本次启动不触发切换。
 * @param previousLibraryRoot 切换前的资源库根目录；LibraryRootChange 用它与 mediaRoot 做 Files.isSameFile 比较，
 *                            判定是否真的换了目录，从而决定是否备份、清记录或改标旧索引；可为 null（初次启动）。
 * @param libraryChangeClearRecords 切换资源库时是否清空收藏/进度/历史/媒体索引等旧记录；刻意用包装类型 Boolean
 *                                  以区分「未配置」与显式 true/false。MediaDatabase 以 !Boolean.FALSE.equals(...) 求值，
 *                                  故 null 与 true 都按「清空」处理，只有显式 false 才保留记录；可为 null。
 */
// 绑定前缀固定为 "venus"：以上组件按宽松命名规则从 venus.* 配置项（或同名命令行参数）绑定，
// 例如 mediaRoot 对应 venus.media-root、probeTimeout 对应 venus.probe-timeout、libraryChangeClearRecords
// 对应 venus.library-change-clear-records；前缀不匹配的配置项不会被吸收也不报错，便于增删运行参数而不改代码。
@ConfigurationProperties("venus")
// 末尾三个组件构成「切换资源库」流程的入参组：libraryChangeId 是幂等键，previousLibraryRoot 用于判定是否真换了目录，
// libraryChangeClearRecords 决定换库后是否清空旧记录。MediaDatabase 在迁移完成后把它们交给 LibraryRootChange.apply，
// 后者在扫描启动前完成目录校验、备份、记录清理/重新关联，并把已处理的请求 id 落库以防重复执行；
// libraryChangeId 为 null 时整个流程直接跳过，因此三者都用可空类型。
public record VenusProperties(Path mediaRoot, Path dataDir, String ffprobe, Duration probeTimeout, String samplePath,
                              String ffmpeg, boolean lanHttp, UUID libraryChangeId, Path previousLibraryRoot,
                              Boolean libraryChangeClearRecords) {

    /**
     * 紧凑构造器（compact constructor）：在 Spring Boot 完成绑定、字段自动赋值之前拦截非法配置。
     *
     * <p>只校验 probeTimeout 的下界，是因为它是唯一有「必须为正」硬约束的组件：MediaProbe 把它直接传给
     * Process.waitFor(timeout, MILLISECONDS)，零或负值会使探测行为失去意义；其余组件允许为 null，
     * 由使用方按需判空，故此处不做全量非空校验。
     *
     * @throws IllegalArgumentException 当 probeTimeout 为零或负值时抛出，启动因此立即失败。
     *                                  注意：若 probeTimeout 本身为 null，本方法会在调用 isZero() 时抛 NullPointerException，
     *                                  该情形未被显式处理。
     */
    public VenusProperties {
        // 用 isZero/isNegative 覆盖「等于零」与「小于零」两种非法值，只接受严格正数；
        // 此处不重新赋值任何组件，record 会在构造器末尾自动把参数写回字段。
        if (probeTimeout.isZero() || probeTimeout.isNegative()) {
            throw new IllegalArgumentException("媒体探测超时必须大于零。");
        }
    }

    /**
     * 判断是否处于单文件示例模式：以 samplePath 是否配置为唯一依据。
     *
     * <p>示例模式下 LibraryScan 跳过整库扫描、MediaController 把 id 为 "sample" 的请求映射到该样本文件，
     * 用于无需准备媒体库即可演示或排障；其余组件仍按正常流程初始化。
     *
     * @return samplePath 非 null 且去掉首尾空白后非空时返回 true；未配置或仅含空白时返回 false。
     *         该判断无副作用、不访问文件系统，可反复调用。
     */
    public boolean sampleMode() {
        // 用 isBlank() 而非 isEmpty()，把「只写了空格」的配置也视为未配置，避免生成指向空白路径的请求。
        return samplePath != null && !samplePath.isBlank();
    }
}
