package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
class StorageService {

    static final String WORK_DIR = ".venusstream-work";
    private static final Pattern FORBIDDEN = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");
    private static final Pattern DEVICE = Pattern.compile("(?i)^(CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]|CONIN\\$|CONOUT\\$)(\\..*)?$");

    private final LibraryFiles files;
    private final FolderIndex folders;
    private final OwnerStore owners;
    private final LibraryScan scan;

    StorageService(LibraryFiles files, FolderIndex folders, OwnerStore owners, LibraryScan scan) {
        this.files = files;
        this.folders = folders;
        this.owners = owners;
        this.scan = scan;
    }

    boolean canWrite(FolderIndex.Folder folder) {
        var path = owners.find().map(OwnerStore.Owner::writePath);
        return !folder.relativePath().isEmpty() && path.isPresent()
                && Path.of(folder.relativePath()).startsWith(Path.of(path.get()));
    }

    void setScope(String folderId) throws IOException {
        FolderIndex.Folder folder = folder(folderId);
        if (folder.relativePath().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择归档内的一个子目录。");
        }
        directory(folder);
        owners.setWritePath(folder.relativePath());
    }

    FolderIndex.Crumb createFolder(String folderId, String requested) throws IOException {
        String name = checkedName(requested);
        Path created = Files.createDirectory(destination(folderId, name));
        String relative = files.root().relativize(created).toString();
        scan.registerFolder(relative, Files.getLastModifiedTime(created).toMillis());
        return folders.findPath(relative).map(folder -> new FolderIndex.Crumb(folder.id(), folder.name()))
                .orElseThrow();
    }

    Path destination(String folderId, String name) throws IOException {
        FolderIndex.Folder folder = folder(folderId);
        if (!canWrite(folder)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此文件夹只提供浏览、播放和下载。");
        }
        return directory(folder).resolve(checkedName(name));
    }

    Path uploadStorage() throws IOException {
        String writable = owners.find().map(OwnerStore.Owner::writePath).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "请先设置可写文件夹。"));
        FolderIndex.Folder folder = folders.findPath(writable).orElseThrow(StorageService::unavailable);
        Path parent = directory(folder);
        Path stage = parent.resolve(WORK_DIR);
        Files.createDirectories(stage);
        if (!stage.toRealPath().equals(stage)) {
            throw unavailable();
        }
        return stage;
    }

    Path directory(FolderIndex.Folder folder) throws IOException {
        Path root = files.root();
        Path expected = root.resolve(folder.relativePath()).normalize();
        if (!expected.startsWith(root) || !Files.isDirectory(expected) || !expected.equals(expected.toRealPath())) {
            throw unavailable();
        }
        return expected;
    }

    FolderIndex.Folder folder(String id) {
        return folders.find(id).orElseThrow(StorageService::unavailable);
    }

    String relative(Path path) throws IOException {
        return files.root().relativize(path).toString();
    }

    static String checkedName(String name) {
        if (name == null || name.isBlank() || name.length() > 240 || !name.equals(name.strip())
                || name.endsWith(".") || FORBIDDEN.matcher(name).find() || DEVICE.matcher(name).matches()
                || name.toLowerCase(Locale.ROOT).equals(WORK_DIR)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件名或文件夹名称无效。");
        }
        return name;
    }

    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "该文件夹不可用。");
    }
}
