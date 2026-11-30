package com.venus.stream.media;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 目录树索引仓储：把媒体库中的文件夹层级写入 library_folder 表，支撑目录浏览与面包屑。
 * 处于数据访问层，与 LibraryScan（扫描时逐目录登记、扫描后标记缺失）协作，
 * 并为 MediaIndex 提供 parentOf 这一路径工具方法，供媒体条目写入 parent_path 列。
 * 设计上以 relative_path 为业务唯一键、id 仅作稳定标识：根用固定字符串 ROOT，
 * 其余目录用 UUID；扫描通过 last_seen_scan 判断哪些目录本轮未出现再置 available=0，
 * 与媒体表「只标记不物理删除」的策略一致，从而保留目录结构直到下一轮确认。
 * 之所以把列名的动态拼接（load 方法）限制在内部枚举值上，是为了在不引入用户输入的前提下
 * 复用单条查询，既简化代码又天然避免 SQL 注入。
 */
@Repository
class FolderIndex {

    /** 根目录在表中的固定 id；用常量而非 UUID，保证每次扫描都指向同一个根条目。 */
    static final String ROOT = "root";

    /** 执行 library_folder 全部 SQL 的 JdbcTemplate。 */
    private final JdbcTemplate jdbc;

    /**
     * 构造目录索引仓储。
     * @param jdbc 已配置的 JdbcTemplate
     */
    FolderIndex(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 求某相对路径的父目录路径；无父级（根目录或单段路径）时返回空串。
     * 返回值直接用作媒体条目的 parent_path 与目录浏览的查询键。
     * @param relative 相对路径
     * @return 父目录相对路径，或空串表示根
     */
    static String parentOf(String relative) {
        Path parent = Path.of(relative).getParent();
        return parent == null ? "" : parent.toString();
    }

    /**
     * 登记或更新一个目录（静态版本，便于无实例上下文的调用）。
     * 以 relative_path 为冲突键 upsert；根路径（空串）使用固定 id ROOT 与名称「影片库」，
     * parent_path 记 null 以表示层级顶点。每次登记刷新 modified_at、恢复 available 并写入 scanId。
     * @param jdbc JdbcTemplate
     * @param path 相对路径，空串代表根
     * @param modifiedAt 目录最后修改时间（毫秒）
     * @param scanId 本轮扫描 id 或外部来源标记
     */
    static void remember(JdbcTemplate jdbc, String path, long modifiedAt, String scanId) {
        // 空串约定为根目录，走固定 id 与特殊名称分支。
        boolean root = path.isEmpty();
        // ON CONFLICT(relative_path)：同名目录重扫只更新修改时间/可见性/扫描轮次，不重复插入。
        jdbc.update("""
                INSERT INTO library_folder (id, relative_path, parent_path, name, modified_at, available, last_seen_scan)
                VALUES (?, ?, ?, ?, ?, 1, ?)
                ON CONFLICT(relative_path) DO UPDATE SET modified_at=excluded.modified_at,
                    available=1, last_seen_scan=excluded.last_seen_scan
                """, root ? ROOT : UUID.randomUUID().toString(), path, root ? null : parentOf(path),
                root ? "影片库" : Path.of(path).getFileName().toString(), modifiedAt, scanId);
    }

    /**
     * 实例版登记目录，委托给静态实现。
     * @param path 相对路径
     * @param modifiedAt 目录最后修改时间（毫秒）
     * @param scanId 本轮扫描 id
     */
    void remember(String path, long modifiedAt, String scanId) {
        remember(jdbc, path, modifiedAt, scanId);
    }

    /**
     * 整库标记缺失目录：把除根外、本轮未出现且仍可用的目录置 available=0。
     * 根条目（id=ROOT）永不标记缺失，避免目录树失去顶点。
     * @param scanId 本轮扫描 id
     */
    void markMissing(String scanId) {
        // id<>ROOT 保护根；last_seen_scan<>? 只动本轮未登记者；available=1 避免重复更新。
        jdbc.update("UPDATE library_folder SET available=0 WHERE id<>? AND last_seen_scan<>? AND available=1",
                ROOT, scanId);
    }

    /**
     * 局部标记缺失目录：仅针对给定路径及其子树把本轮未出现的可用目录置 available=0。
     * 与 MediaIndex.markMissingUnder 的前缀策略一致，用带分隔符的前缀防止误伤同名前缀目录。
     * @param path 变更目录相对路径
     * @param scanId 本轮扫描 id
     */
    void markMissingUnder(String path, String scanId) {
        String prefix = path + java.io.File.separator;
        jdbc.update("""
                UPDATE library_folder SET available=0 WHERE id<>? AND available=1 AND last_seen_scan<>?
                AND (relative_path=? OR substr(relative_path,1,length(?))=?)
                """, ROOT, scanId, path, prefix, prefix);
    }

    /**
     * 按目录 id 查找可用目录。
     * @param id 目录 id
     * @return 命中则返回 Folder，否则空
     */
    Optional<Folder> find(String id) {
        return load("id", id);
    }

    /**
     * 按相对路径查找可用目录，面包屑逐级回溯时使用。
     * @param relativePath 相对路径
     * @return 命中则返回 Folder，否则空
     */
    Optional<Folder> findPath(String relativePath) {
        return load("relative_path", relativePath);
    }

    /**
     * 列出某父目录下的可用子目录（仅一层）。
     * 结果不含排序，交由上层按需用中文自然排序展示；只返回 available=1 的条目。
     * @param relativePath 父目录相对路径
     * @return 直接子目录列表
     */
    List<Folder> children(String relativePath) {
        // parent_path 精确匹配实现单层查询；available=1 过滤已移出的目录。
        return jdbc.query("""
                SELECT id, relative_path, parent_path, name, modified_at FROM library_folder
                WHERE parent_path=? AND available=1
                """, (row, n) -> new Folder(row.getString(1), row.getString(2), row.getString(3),
                row.getString(4), row.getLong(5)), relativePath);
    }

    /**
     * 由当前目录沿 parent_path 逐级向上回溯生成面包屑，最后反转为「根 → 当前」顺序。
     * 父路径为 null（根）或父目录已不可用/缺失时终止，避免死循环或越界。
     * @param folder 当前目录
     * @return 从根到当前的 Crumb 列表
     */
    List<Crumb> breadcrumbs(Folder folder) {
        List<Crumb> crumbs = new ArrayList<>();
        Folder current = folder;
        while (current != null) {
            crumbs.add(new Crumb(current.id(), current.name()));
            String parent = current.parentPath();
        // 逐级向上；任一祖先缺失即停止，返回已收集的部分面包屑而非报错。
            current = parent == null ? null : findPath(parent).orElse(null);
        }
        // 回溯得到的是「当前 → 根」，反转后才是展示用的「根 → 当前」。
        Collections.reverse(crumbs);
        return crumbs;
    }

    /**
     * 按指定列与值加载单个可用目录，供 find/findPath 复用。
     * column 只能是调用方传入的内部常量（id 或 relative_path），不来自用户输入，
     * 因此把列名拼进 SQL 是安全的，不会出现 SQL 注入；值始终用 ? 绑定。
     * @param column 查询列名（内部枚举）
     * @param value 列值
     * @return 首个命中的 Folder，否则空
     */
    private Optional<Folder> load(String column, String value) {
        return jdbc.query("SELECT id,relative_path,parent_path,name,modified_at FROM library_folder WHERE "
                        + column + "=? AND available=1",
                (row, n) -> new Folder(row.getString(1), row.getString(2), row.getString(3),
                        row.getString(4), row.getLong(5)), value).stream().findFirst();
    }

    /** 目录条目：id、相对路径、父路径、显示名与修改时间（毫秒）。 */
    record Folder(String id, String relativePath, String parentPath, String name, long modifiedAt) {
    }

    /** 面包屑节点：目录 id 与显示名。 */
    record Crumb(String id, String name) {
    }
}
