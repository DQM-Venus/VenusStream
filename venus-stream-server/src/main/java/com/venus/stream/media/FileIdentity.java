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

final class FileIdentity {
    private FileIdentity() {
    }

    static String read(Path path, BasicFileAttributes attributes) {
        if (!Platform.isWindows()) return null;
        var kernel = Kernel.INSTANCE;
        String absolute = path.toAbsolutePath().toString();
        String qualified = absolute.startsWith("\\\\")
                ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
        var handle = kernel.CreateFileW(new WString(qualified), 0x80, 7, null, 3, 0x200000, null);
        if (handle == null || Pointer.nativeValue(handle) == -1L) return null;
        try (var id = new Memory(24); var standard = new Memory(24)) {
            // FILE_ID_INFO 含卷序列号和文件编号。多链接文件交由用户确认。
            if (kernel.GetFileInformationByHandleEx(handle, 18, id, 24) == 0
                    || kernel.GetFileInformationByHandleEx(handle, 1, standard, 24) == 0
                    || standard.getInt(16) != 1) return null;
            return HexFormat.of().formatHex(id.getByteArray(0, 24)) + "-" + attributes.creationTime().toMillis();
        } finally {
            kernel.CloseHandle(handle);
        }
    }

    public interface Kernel extends StdCallLibrary {
        Kernel INSTANCE = Native.load("kernel32", Kernel.class);

        Pointer CreateFileW(WString name, int access, int share, Pointer security, int disposition, int flags, Pointer template);
        int GetFileInformationByHandleEx(Pointer handle, int type, Pointer result, int size);
        int CloseHandle(Pointer handle);
    }
}
