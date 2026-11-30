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

/**
 * 存储管理 HTTP 控制器：暴露「设置可写文件夹」与「新建子文件夹」两个管理端点。
 *
 * <p>【架构位置】位于最外层 Web 层，只做鉴权、参数编解码与状态码转换，实际路径计算与索引登记
 * 全部委托给 StorageService；与 UploadController 共用同一个 StorageService 实例，因此两者对
 * 「可写范围」的判定完全一致，并协作 AppSecurity 做本机来源校验。
 *
 * <p>【关键设计取舍与约束】「设为可写文件夹」用 PUT /api/storage/scope 且强制 AppSecurity.local：
 * 写入范围是全局性高权限配置，只允许在服务端电脑上操作，杜绝远程篡改上传落点；它是一次覆盖式
 * 设定，重新选定会整体替换旧的写入范围。新建文件夹则要求目标落在当前可写范围内，同名冲突转 409。
 * 二者都延续「仅本机 + 收窄到单一子树」的最小写入面原则。
 *
 * <p>【为什么这样设计】Windows 私人媒体库把上传落点开放给网络会带来越权写入风险；把范围变更
 * 限定在本机、把目录创建限定在已授权子树内，可让 tus 断点续传与 NTFS 硬链接发布始终发生在受控
 * 目录里。端点保持无状态、语义清晰：PUT 覆盖式设置返回 204，POST 创建成功 201、重复即 409。
 */
@RestController
class StorageController {

    // 唯一依赖：路径与索引操作全部下沉到此服务，控制器不直接触碰磁盘。
    private final StorageService storage;

    /**
     * @param storage 存储服务，由 Spring 注入，与 UploadController 共享同一实例
     */
    StorageController(StorageService storage) {
        this.storage = storage;
    }

    /**
     * PUT /api/storage/scope：把请求体中的 folderId 设为全局唯一可写文件夹（覆盖旧值）。
     * 鉴权条件：仅接受来自服务端本机的请求（AppSecurity.local 校验 Host 白名单 + 回环对端），
     * 否则 403；这是全局写入范围变更，故不依赖登录会话而用「本机」这一更强的物理边界。
     * @param body 含 folderId 的请求体
     * @param request 用于判定是否本机发起
     * @return 204 No Content 表示设置成功
     * @throws ResponseStatusException 非本机 403 / folderId 是根或目录不可用 400/404
     * @throws IOException 目录校验失败
     */
    @PutMapping("/api/storage/scope")
    ResponseEntity<Void> setScope(@RequestBody Scope body, HttpServletRequest request) throws IOException {
        // 仅本机限制：Host 与 TCP 对端都必须是回环，远程请求一律拒绝，防止篡改上传落点。
        if (!AppSecurity.local(request)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "请在服务端电脑上设置可写文件夹。");
        }
        storage.setScope(body.folderId());
        return ResponseEntity.noContent().build();
    }

    /**
     * POST /api/folders/{id}/children：在指定父目录下新建子文件夹。
     * 成功返回 201 与新建目录的 Crumb；FileAlreadyExistsException 统一转 409。
     * 前置条件：父目录必须落在当前可写范围内，否则由 StorageService 抛 403。
     * @param id 父目录索引 id（路径变量）
     * @param body 含新建名称的请求体
     * @return 201 + Crumb(id, name)
     * @throws ResponseStatusException 越权 403 / 名称非法 400 / 目录不可用 404 / 同名 409
     * @throws IOException 磁盘创建失败
     */
    @PostMapping("/api/folders/{id}/children")
    ResponseEntity<FolderIndex.Crumb> mkdir(@PathVariable String id, @RequestBody Name body) throws IOException {
        try {
            return ResponseEntity.status(HttpStatus.CREATED).body(storage.createFolder(id, body.name()));
        // 同名创建抛 FileAlreadyExistsException，转成语义明确的 409。
        } catch (FileAlreadyExistsException exception) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "已有同名项目，请换一个名称。");
        }
    }

    /** 设置可写范围的请求体：folderId 为目标子目录索引 id。 */
    record Scope(String folderId) {
    }

    /** 新建目录请求体：name 为待校验的文件夹名称。 */
    record Name(String name) {
    }
}
