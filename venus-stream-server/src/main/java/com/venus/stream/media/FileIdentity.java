package com.venus.stream.media;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Platform;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HexFormat;

/**
 * Windows 文件身份读取工具：通过 JNA 调用 kernel32 取得 FILE_ID_INFO，为同名文件在
 * NTFS 卷内改名/移动后重关联收藏与进度提供稳定标识。
 * 处于基础设施层，被 LibraryScan.inspect 与 registerPublished 调用，结果写入 media.file_identity，
 * 再由 MediaIndex.identify 用它在扫描时把旧索引条目重定位到新路径。
 * 只支持 Windows；非 Windows 平台直接返回 null，让上层降级为「不重关联」而不报错。
 * 之所以把 64 位文件编号与卷序列号连同创建时间一起作为身份，是为了在同一 NTFS 卷内
 * 唯一标识文件；跨卷移动会改变卷序列号，身份随之失效，这是刻意接受的边界。
 */
final class FileIdentity {
    /** 工具类，禁止实例化。 */
    private FileIdentity() {
    }

    /**
     * 读取文件的稳定身份字符串；非 Windows 或任一步失败时返回 null。
     * 以扩展长度路径前缀调用 CreateFileW 打开句柄，再取 FILE_ID_INFO（类型 18）与
     * FileStandardInfo（类型 1）确认链接数为 1，最后把 24 字节身份信息转十六进制并拼上创建时间。
     * @param path 文件路径
     * @param attributes 已取得的基本属性，用于取创建时间与避免重复 IO
     * @return 身份字符串（十六进制 + '-' + 创建时间毫秒），或 null 表示不可用/不适用
     */
    static String read(Path path, BasicFileAttributes attributes) {
        // 文件身份依赖 Windows kernel32 的 FILE_ID_INFO，其他平台不做重关联，直接降级。
        if (!Platform.isWindows()) return null;
        var kernel = Kernel.INSTANCE;
        String absolute = path.toAbsolutePath().toString();
        // 构造 Windows 扩展长度路径前缀：普通绝对路径直接加前缀，UNC 路径改写为 UNC 专用形式，
        // 目的是突破 MAX_PATH 限制并正确打开长路径或特殊名称的文件。
        String qualified = absolute.startsWith("\\\\")
                ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
        // 以只读属性访问、共享全部、打开已有文件、带备份语义标志打开句柄，以便对文件取信息。
        var handle = kernel.CreateFileW(new WString(qualified), 0x80, 7, null, 3, 0x200000, null);
        // CreateFileW 失败返回 INVALID_HANDLE_VALUE（-1）；取不到句柄则放弃，不抛异常。
        if (handle == null || Pointer.nativeValue(handle) == -1L) return null;
        // 两块 24 字节缓冲：分别承接 FILE_ID_INFO 与 FileStandardInfo 结构。
        try (var id = new Memory(24); var standard = new Memory(24)) {
            // FILE_ID_INFO 含卷序列号和文件编号。多链接文件交由用户确认。
        // 依次取 FILE_ID_INFO(18) 与 FileStandardInfo(1)；任一失败返回 null。
        // 再校验链接数为 1（NumberOfLinks），多链接文件身份不唯一，保守放弃自动重关联，
        // 交由用户确认，避免把进度错挂到硬链接的另一个名字。
            if (kernel.GetFileInformationByHandleEx(handle, 18, id, 24) == 0
                    || kernel.GetFileInformationByHandleEx(handle, 1, standard, 24) == 0
                    || standard.getInt(16) != 1) return null;
        // 把 24 字节身份信息（卷序列号 + 文件编号等）转成十六进制，并拼上创建时间毫秒。
        // 创建时间参与可进一步降低编号复用带来的碰撞；跨卷移动会改变卷序列号使身份失效，
        // 这是刻意接受的边界——跨卷等同删除加新建，不做自动重关联。
            return HexFormat.of().formatHex(id.getByteArray(0, 24)) + "-" + attributes.creationTime().toMillis();
        } finally {
        // finally 中关闭句柄，避免扫描大目录时句柄泄漏。
            kernel.CloseHandle(handle);
        }
    }

    /**
     * kernel32 的 JNA 映射（StdCallLibrary，Windows 调用约定）。
     * 仅声明本工具用到的三个函数：CreateFileW、GetFileInformationByHandleEx、CloseHandle。
     */
    public interface Kernel extends StdCallLibrary {
        // 加载系统 kernel32 动态库；单例由 JNA 缓存，多次调用 read 复用同一实例。
        Kernel INSTANCE = Native.load("kernel32", Kernel.class);

        /** 打开/创建文件并返回句柄（失败为 INVALID_HANDLE_VALUE）。 */
        Pointer CreateFileW(WString name, int access, int share, Pointer security, int disposition, int flags, Pointer template);
        /** 按信息类（如 18=FILE_ID_INFO、1=FileStandardInfo）把结构体写入缓冲，返回 0 表示失败。 */
        int GetFileInformationByHandleEx(Pointer handle, int type, Pointer result, int size);
        /** 关闭句柄。 */
        int CloseHandle(Pointer handle);
    }
}
