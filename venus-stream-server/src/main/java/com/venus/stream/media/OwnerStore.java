package com.venus.stream.media;

import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 网页所有者账户的持久化存储，直接以 JdbcTemplate 操作 library_owner 表。
 * 【架构位置】被 OwnerController（开户）与 AppSecurity.venusUsers（登录校验）共同读取，是单账户模型在数据层的唯一入口。
 * 【协作】与 BCrypt PasswordEncoder 配合：本类只存取 password_hash 密文，不参与加解密；账户的可写目录路径也记录在此表。
 * 【单账户约束】账户固定以主键 id=1 存放，整张表只允许一条记录；create 用 ON CONFLICT(id) DO NOTHING 保证并发开户时只有一个请求能成功插入。
 * 【并发/无状态】无实例状态，仅有 JdbcTemplate；并发安全由数据库主键约束与 UPSERT 语义保证，不依赖应用层锁。
 * 【为什么这样设计】私人媒体库只需一个所有者，用固定主键可省去账户列表与权限表；把幂等与唯一性交给数据库，避免应用内先查后插的竞态。
 */
@Repository
class OwnerStore {

    // 数据库访问模板；本类全部读写都经它，不缓存账户数据，保证多实例部署时看到同一份持久化状态。
    private final JdbcTemplate jdbc;

    /**
     * 注入 JdbcTemplate。
     * @param jdbc 由 Spring 管理的数据库访问模板。
     */
    OwnerStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 读取唯一的账户记录。
     * @return 存在则返回包含用户名、BCrypt 密码哈希与写入路径的 Owner；表为空时返回 Optional.empty()。
     * 边界：SQL 固定按 id=1 查询，配合 stream().findFirst()；因主键唯一，最多一条结果。
     * 该值用于会话探测的 configured 标志、登录校验与开户冲突判断。
     */
    Optional<Owner> find() {
        // 固定读 id=1；write_path 可为 null，表示尚未配置可写目录。
        return jdbc.query("SELECT username,password_hash,write_path FROM library_owner WHERE id=1",
                (row, n) -> new Owner(row.getString(1), row.getString(2), row.getString(3)))
                .stream().findFirst();
    }

    /**
     * 创建唯一账户，仅在尚不存在时生效。
     * @param username 已通过格式校验的用户名。
     * @param passwordHash BCrypt 编码后的密码哈希，本方法不再做加密。
     * @return 实际插入成功返回 true；因 id=1 已存在而被 ON CONFLICT 跳过返回 false。
     * 失败/边界：不校验输入合法性（由 OwnerController.setup 负责）；并发调用时数据库的 DO NOTHING 保证至多一个返回 true，其余返回 false，从而把账户已创建转成 409 冲突。
     */
    boolean create(String username, String passwordHash) {
        // 以固定主键 1 插入；ON CONFLICT(id) DO NOTHING 把唯一性交给数据库，避免先查后插的竞态。
        return jdbc.update("""
                INSERT INTO library_owner (id, username, password_hash) VALUES (1,?,?)
                ON CONFLICT(id) DO NOTHING
                """, username, passwordHash) == 1;
    }

    /**
     * 更新唯一账户的可写目录路径。
     * @param writePath 新的写入路径；允许为 null 表示清空。
     * @return 无；影响行数不由调用方检查。
     * 边界：账户不存在时 UPDATE 影响 0 行且静默返回，调用方需自行确保账户已建立。
     */
    void setWritePath(String writePath) {
        // 固定更新 id=1；此处不加存在性判断，写入路径由上层在账户创建后设置。
        jdbc.update("UPDATE library_owner SET write_path=? WHERE id=1", writePath);
    }

    /**
     * 账户在应用内的不可变数据载体。
     * 三个分量依次为用户名、BCrypt 密码哈希、可写目录路径（可为 null）。
     */
    record Owner(String username, String passwordHash, String writePath) {
    }
}
