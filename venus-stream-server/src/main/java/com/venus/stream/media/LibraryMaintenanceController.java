package com.venus.stream.media;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 媒体库维护端点：提供数据库备份、缺失条目/目标查询与手动重关联，全部限定仅本机访问。
 * 处于 Web 层，URI 前缀 /api/maintenance；协作 DatabaseBackups（备份）、MediaIndex（查询/重关联）、
 * LibraryFiles（重关联时校验目标文件）与 AppSecurity（本机判定）。
 * 之所以每个端点都先调用 local() 做 403 拦截，是因为这些操作会写库、读磁盘甚至迁移用户数据，
 * 不能暴露给局域网内的其他设备；查询类端点返回 no-store 避免维护数据被缓存。
 * GET 为只读且幂等，POST /backups 每次生成新快照、POST /relink 依赖前置状态校验（非幂等、需刷新后重试）。
 */
@RestController
@RequestMapping("/api/maintenance")
class LibraryMaintenanceController {
    /** 数据库备份组件：列出与创建 SQLite 快照。 */
    private final DatabaseBackups backups;
    /** 媒体索引组件：查询缺失/目标候选并执行重关联。 */
    private final MediaIndex media;
    /** 路径工具：重关联时确认目标文件真实存在。 */
    private final LibraryFiles files;

    /**
     * 构造维护控制器，注入所需组件。
     * @param backups 备份组件
     * @param media 媒体索引组件
     * @param files 路径校验组件
     */
    LibraryMaintenanceController(DatabaseBackups backups, MediaIndex media, LibraryFiles files) {
        this.backups = backups;
        this.media = media;
        this.files = files;
    }

    /**
     * GET /api/maintenance/backups：列出已有的数据库备份快照。
     * 仅本机可调用；只读、幂等。响应设 no-store，避免备份清单被缓存。
     * @param request 用于本机判定的 HTTP 请求
     * @return 200 + 快照列表
     * @throws IOException 读取备份目录失败
     */
    @GetMapping("/backups")
    ResponseEntity<List<DatabaseBackups.Snapshot>> backups(HttpServletRequest request) throws IOException {
        local(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(backups.list());
    }

    /**
     * POST /api/maintenance/backups：立即创建一份数据库备份并返回 201。
     * 仅本机可调用；每次调用都产生新快照，故非幂等。创建失败统一转 503。
     * @param request 用于本机判定的 HTTP 请求
     * @return 201 CREATED + 新建快照
     */
    @PostMapping("/backups")
    ResponseEntity<DatabaseBackups.Snapshot> backup(HttpServletRequest request) {
        local(request);
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(backups.create());
        // 备份失败（IO 或 SQL）统一映射为 503，附带原始异常便于排查，不暴露细节给前端。
        } catch (IOException | SQLException exception) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "无法创建数据库备份。", exception);
        }
    }

    /**
     * GET /api/maintenance/missing：查询可作为重关联来源的缺失媒体条目。
     * 仅本机、只读、幂等；query 去首尾空白后按相对路径子串过滤（由 MediaIndex.relinkOptions 处理）。
     * @param request 用于本机判定的 HTTP 请求
     * @param query 可选的路径过滤串，默认空串表示不过滤
     * @return 缺失条目候选列表
     */
    @GetMapping("/missing")
    List<MediaIndex.RelinkEntry> missing(HttpServletRequest request, @RequestParam(defaultValue = "") String query) {
        local(request);
        return media.relinkOptions(false, query.strip());
    }

    /**
     * GET /api/maintenance/targets：查询仍在库内、可作为重关联目标的媒体条目。
     * 仅本机、只读、幂等；与 /missing 相对，走 available=true 分支。
     * @param request 用于本机判定的 HTTP 请求
     * @param query 可选的路径过滤串
     * @return 在库目标候选列表
     */
    @GetMapping("/targets")
    List<MediaIndex.RelinkEntry> targets(HttpServletRequest request, @RequestParam(defaultValue = "") String query) {
        local(request);
        return media.relinkOptions(true, query.strip());
    }

    /**
     * POST /api/maintenance/relink：把一个缺失条目关联到一个仍在库内的同类文件，迁移收藏与进度。
     * 仅本机可调用；成功返回 204。该操作改变索引与用户数据，非幂等，重复提交可能因状态已变而冲突；
     * 目标合法性、同类与文件存在性由 MediaIndex.relink 校验，不满足时抛 409，前端按提示刷新后重试。
     * @param request 用于本机判定的 HTTP 请求
     * @param input 含 missingId（缺失条目）与 targetId（目标条目）的请求体
     * @return 204 No Content
     * @throws IOException 目标路径校验失败时由下层抛出
     */
    @PostMapping("/relink")
    ResponseEntity<Void> relink(HttpServletRequest request, @RequestBody Relink input) throws IOException {
        local(request);
        media.relink(files, input.missingId(), input.targetId());
        return ResponseEntity.noContent().build();
    }

    /**
     * 本机访问守卫：非本机请求抛 403，阻止局域网设备执行维护操作。
     * 判定委托 AppSecurity.local；所有端点在任何读写之前先调用本方法。
     * @param request HTTP 请求
     */
    private static void local(HttpServletRequest request) {
        // 仅放行服务端本机发起的请求，维护能力不外放。
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上管理媒体库。");
        }
    }

    /** 重关联请求体：缺失条目 id 与在库目标条目 id。 */
    record Relink(String missingId, String targetId) {
    }
}
