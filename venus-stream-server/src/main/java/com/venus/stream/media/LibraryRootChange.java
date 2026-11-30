package com.venus.stream.media;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.UUID;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 资源库根目录切换的事务性变更器：在用户更换媒体库目录时，原子地改写索引并做幂等保护。
 * 处于维护链路，被上层配置/切换逻辑调用（此处为静态工具，无 Spring 生命周期）；
 * 依赖 DatabaseBackups 做切换前快照，依赖 StorageService.WORK_DIR 定位「旧索引」前缀，
 * 并通过 JdbcTemplate 与 TransactionTemplate 在单个事务内完成所有表改写。
 * 幂等性由 library_root_change(id TEXT PRIMARY KEY) 标记表保证：同一 requestId 重复提交直接返回，
 * 避免网络重试或重复点击导致索引被二次破坏；标记与业务改写在同一事务提交。
 * 之所以区分「清记录」与「保留记录」两条分支，是为了让用户选择是否丢弃收藏与进度：
 * 保留分支把旧相对路径挪到「旧索引」前缀并置 available=0，让随后启动的扫描凭文件身份
 * 把同一文件重新关联回原媒体编号；清记录分支则连同 media 一并删除。
 */
final class LibraryRootChange {
    /** 工具类，禁止实例化。 */
    private LibraryRootChange() {
    }

    /**
     * 应用一次资源库根目录切换，整个过程幂等且事务化。
     * 校验顺序：requestId 为空直接返回 → 新根目录必须存在且可读 → root 与 data 的真实路径
     * 不得互相包含（必须分离）→ 试探性打开目录流确认可遍历 → 建幂等标记表并按 id 去重。
     * 仅当「已存在旧库且并非同一目录」时才做切换前数据库备份；随后在单事务内按分支改写各表并写入标记。
     * @param data 服务数据目录（存放 SQLite 等），不得与根目录互相包含
     * @param root 新的媒体库根目录
     * @param previousRoot 切换前的旧根目录，可为 null（首次配置）
     * @param requestId 本次请求的幂等键，为 null 时不做任何处理
     * @param clearRecords true 清空收藏/进度/历史并删除媒体条目；false 保留以便按文件身份重关联
     * @param existing 是否已有旧库，决定是否需要切换前备份
     * @param jdbc 执行 DDL/DML 的 JdbcTemplate
     * @param transactions 包裹改写的事务模板
     * @throws IOException 根目录不存在/不可读、与 data 未分离或无法遍历时抛出
     * @throws SQLException 数据库操作失败时抛出
     */
    static void apply(Path data, Path root, Path previousRoot, UUID requestId, boolean clearRecords, boolean existing,
                      JdbcTemplate jdbc, TransactionTemplate transactions) throws IOException, SQLException {
        // 无幂等键的请求不做变更（例如首次启动的探测调用），直接返回。
        if (requestId == null) return;
        // 新根目录必须真实存在且为目录，否则后续改写没有任何意义。
        if (root == null || !Files.isDirectory(root)) throw new IOException("新资源库目录不存在或无法读取。");
        // 取真实路径，消除符号链接与相对路径歧义后再做包含关系判断。
        Path actualRoot = root.toRealPath();
        Path actualData = data.toRealPath();
        // root 与 data 必须互不包含：若媒体库落在数据目录内（或反之），扫描会
        // 把 SQLite 文件/备份当媒体处理，或备份被媒体文件污染，故提前拒绝。
        if (actualRoot.startsWith(actualData) || actualData.startsWith(actualRoot)) {
            throw new IOException("资源库目录与服务数据目录需要分开。");
        }
        // 在启动扫描前验证目录可以打开。
        // 试探性打开目录流：在真正改库前先确认目录可遍历，避免改完索引却发现读不了。
        try (var contents = Files.newDirectoryStream(actualRoot)) {
            contents.iterator().hasNext();
        }

        String id = requestId.toString();
        // 幂等标记表：以 requestId 为主键，记录该切换是否已执行过。
        jdbc.execute("CREATE TABLE IF NOT EXISTS library_root_change (id TEXT PRIMARY KEY)");
        // 同一 requestId 已执行过则直接返回，保证网络重试/重复提交不会二次破坏索引。
        if (Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM library_root_change WHERE id=?)", Boolean.class, id))) return;
        // sameRoot：旧根目录与新根目录实为同一目录（含符号链接指向相同），此时只补写标记、
        // 不做任何索引改写，避免无谓地清空收藏或触发全量重扫。
        boolean sameRoot = previousRoot != null && Files.isDirectory(previousRoot) && Files.isSameFile(previousRoot, actualRoot);
        // 仅「已有旧库且切换到不同目录」才需要在破坏性改写前留一份备份。
        if (existing && !sameRoot) {
        // 切换前快照：以 manual 标签保存当前数据库，供误操作后回滚。
            var backup = DatabaseBackups.snapshot(data, "manual");
            LoggerFactory.getLogger(LibraryRootChange.class).info("切换资源库前的备份已保存为 {}。", backup.name());
        }

        // 所有表改写与幂等标记写入放在同一事务：要么全部生效，要么整体回滚。
        transactions.executeWithoutResult(status -> {
        // 同一目录时跳过改写，仅在事务末尾补写幂等标记。
            if (!sameRoot) {
        // 切换后旧票据指向的路径/文件已失效，连同已完成上传记录一并清空；
        // 同时把 library_owner.write_path 重置，避免继续往旧的上传落点写入。
                jdbc.update("DELETE FROM playback_ticket");
                jdbc.update("DELETE FROM completed_upload");
                jdbc.update("UPDATE library_owner SET write_path=NULL");
        // 目录树整体作废，由切换后启动的扫描按新根目录重建。
                jdbc.update("DELETE FROM library_folder");
        // 清记录分支：用户选择放弃收藏与进度，连同媒体条目一并删除。
                if (clearRecords) {
        // 依次删除收藏、进度、播放历史、阅读进度与媒体主表；删除后扫描从零建立新索引，
        // 不保留任何旧编号。
                    jdbc.update("DELETE FROM media_favorite");
                    jdbc.update("DELETE FROM media_progress");
                    jdbc.update("DELETE FROM playback_history");
                    jdbc.update("DELETE FROM reader_progress");
                    jdbc.update("DELETE FROM media");
        // 保留记录分支：不删除媒体条目，改走「旧索引」前缀 + 文件身份重关联。
                } else {
                    // 旧路径从可用索引中移开，扫描时仅用文件身份重新关联同一文件。
        // 把工作目录内的「旧索引」前缀作为旧路径的临时归置处；带分隔符避免前缀歧义。
                    String retired = StorageService.WORK_DIR + File.separator + "旧索引" + File.separator;
        // 把所有未打该前缀的旧条目相对路径改为「旧索引/<id>」、parent_path 清空、available=0；
        // 让它们退出可用索引，随后启动的扫描凭 file_identity 在新根目录里找到同一文件，
        // 再把这些条目重关联回原媒体编号，从而保留收藏与播放进度。
                    jdbc.update("""
                            UPDATE media SET relative_path=? || id, parent_path='', available=0
                            WHERE substr(relative_path,1,length(?))<>?
                            """, retired, retired, retired);
                }
            }
        // 与上面的改写同事务写入幂等标记：标记落库即表示本次切换已完成。
            jdbc.update("INSERT INTO library_root_change (id) VALUES (?)", id);
        });
    }
}
