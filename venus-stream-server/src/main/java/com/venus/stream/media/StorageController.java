package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
class StorageController {

    private final StorageService storage;

    StorageController(StorageService storage) {
        this.storage = storage;
    }

    @PutMapping("/api/storage/scope")
    ResponseEntity<Void> setScope(@RequestBody Scope body, HttpServletRequest request) throws IOException {
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上设置可写文件夹。");
        }
        storage.setScope(body.folderId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/folders/{id}/children")
    ResponseEntity<FolderIndex.Crumb> mkdir(@PathVariable String id, @RequestBody Name body) throws IOException {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(storage.createFolder(id, body.name()));
        } catch (FileAlreadyExistsException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有同名项目，请换一个名称。");
        }
    }

    record Scope(String folderId) {
    }

    record Name(String name) {
    }
}
