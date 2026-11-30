package com.venus.stream.media;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 媒体库的可写范围与落盘路径服务：集中判定「哪些目录允许写入」，并把用户提供的文件名、文件夹 id
 * 安全地解析为媒体库内的绝对路径，同时负责新建文件夹与上传暂存目录的定位。
 *
 * <p>【架构位置】处于「HTTP 控制器 → 本服务 → 文件系统 + 索引」的中间层：StorageController（设置
 * 可写范围、新建目录）与 UploadController（tus 上传落点、发布）都只经本类访问磁盘；本类再协作
 * LibraryFiles（媒体库根与扩展名/MIME）、FolderIndex（目录索引）、OwnerStore（持有 write_path 的账户）
 * 与 LibraryScan（登记新建/发布条目）。路径计算集中一处，便于统一施加越权防护。
 *
 * <p>【关键设计取舍与约束】写入权限不是逐目录授权，而是由 OwnerStore.write_path 保存「唯一一个可写
 * 子树」的相对路径，判定统一用 Path.startsWith 按路径段做前缀包含（canWrite）；根目录（relativePath
 * 为空）永不可写，避免把整库开放为上传落点。所有解析都经 normalize + startsWith + toRealPath 三重
 * 校验（directory），既挡 ../ 穿越，也挡符号链接/junction 指向库外。文件名经黑名单正则与 Windows
 * 保留设备名双重过滤（checkedName）。「设为可写文件夹」仅允许服务端本机发起。
 *
 * <p>【为什么这样设计】这是 Windows 上的本机私人媒体库，上传走 tus 断点续传（单文件最大 64 GiB），
 * 发布时用 NTFS 硬链接把缓存文件落到媒体目录并登记索引；写入面必须收窄到单一子树，路径解析必须
 * 幂等（同一 folderId/名称多次解析得到同一真实路径），才能让上传、同名冲突检测与硬链接发布保持一致。
 */
@Service
class StorageService {

    // 上传暂存目录名，位于可写子树下：tus 分片与发布前的 .part 文件都放这里；
    // 以点开头且被 checkedName 专门拉黑，防止用户建同名目录干扰上传或换库时的旧索引归置。
    static final String WORK_DIR = ".venusstream-work";
    // 文件名黑名单正则：拦截 Windows 路径分隔符、通配符以及冒号、引号、尖括号、竖线与控制字符；
    // 这些字符会被文件系统解释或破坏相对路径语义，一律拒绝（用 find 做子串匹配）。
    private static final Pattern FORBIDDEN = Pattern.compile("[\\\\/:*?\"<>|\\p{Cntrl}]");
    // Windows 保留设备名（CON/PRN/AUX/NUL/COM1-9/LPT1-9 含上标数字变体、CONIN$/CONOUT$）及带扩展名形式；
    // 这些名字在 Win32 命名空间指向设备而非普通文件，创建会失败或被重定向，必须整体拦下（忽略大小写）。
    private static final Pattern DEVICE = Pattern.compile("(?i)^(CON|PRN|AUX|NUL|COM[0-9¹²³]|LPT[0-9¹²³]|CONIN\\$|CONOUT\\$)(\\..*)?$");

    // 媒体库根路径与扩展名/MIME 判定的入口，所有路径都相对它解析。
    private final LibraryFiles files;
    // 目录索引：按 id / 相对路径查记录，新建目录后用它取回 Crumb。
    private final FolderIndex folders;
    // 账户存储：write_path（可写子树）唯一存放处，find() 返回 Optional<Owner>。
    private final OwnerStore owners;
    // 扫描器：把新建目录与发布文件即时登记进索引，无需等下一轮全量扫描。
    private final LibraryScan scan;

    /**
     * 由 Spring 注入四个协作者构造；本类自身无可变状态，全部状态都在协作者（数据库/文件系统）里。
     * @param files 媒体库根路径提供者
     * @param folders 目录索引
     * @param owners 保存 write_path 的账户存储
     * @param scan 索引登记器
     */
    StorageService(LibraryFiles files, FolderIndex folders, OwnerStore owners, LibraryScan scan) {
        this.files = files;
        this.folders = folders;
        this.owners = owners;
        this.scan = scan;
    }

    /**
     * 判定某文件夹是否落在当前「唯一可写子树」内，是上传与新建目录共用的前置权限检查。
     * 仅当目录相对路径非空、账户已配置 write_path、且该相对路径以 write_path 为前缀时返回 true。
     * 用 Path.startsWith 按路径段比较而非字符串前缀，避免「剧集」误匹配「剧集备份」这类越权。
     * @param folder 待检查的目录索引记录，relativePath 为相对媒体库根的路径
     * @return true 表示可写；根目录（relativePath 为空）或未设置 write_path 一律为 false
     */
    boolean canWrite(FolderIndex.Folder folder) {
        // write_path 是相对路径字符串；账户/配置缺失时 path 为空，短路后直接判不可写。
        var path = owners.find().map(OwnerStore.Owner::writePath);
        // 三重条件：非空排除根、isPresent 要求已设范围、startsWith 保证不越出该子树。
        return !folder.relativePath().isEmpty() && path.isPresent()
                && Path.of(folder.relativePath()).startsWith(Path.of(path.get()));
    }

    /**
     * 把某个子目录设为全局唯一可写范围，重新选定会直接覆盖替换旧的 write_path。
     * 拒绝把媒体库根设为可写范围；持久化前先经 directory() 确认目标真实存在且未越界。
     * @param folderId 目录索引 id，必须是归档内的子目录而非根
     * @throws IOException 目标目录不存在/越界等由 directory 校验失败时抛出
     * @throws ResponseStatusException 传入根目录时返回 400
     */
    void setScope(String folderId) throws IOException {
        FolderIndex.Folder folder = folder(folderId);
        // 根目录 relativePath 为空，不允许作为写入范围：否则整个媒体库都变成上传落点。
        if (folder.relativePath().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请选择归档内的一个子目录。");
        }
        // 先确认目录真实可用（防穿越/软链），再写库，避免持久化一个非法路径。
        directory(folder);
        // 覆盖式更新：新子树整体替换旧值，原目录随之失去写权限。
        owners.setWritePath(folder.relativePath());
    }

    /**
     * 在当前可写范围内新建子文件夹，立即登记进目录索引并返回面包屑。
     * 名称先经 checkedName 过滤，目标由 destination() 解析（内含 canWrite 与 directory 校验），
     * 因此新建目录必然位于可写子树内，无法借它把目录建到库外。
     * @param folderId 父目录索引 id，必须落在可写范围
     * @param requested 用户请求的文件夹名
     * @return 新建目录对应的 Crumb(id, name)，供前端面包屑展示
     * @throws ResponseStatusException 名称非法 400 / 越权 403 / 目录不可用 404
     * @throws IOException 磁盘创建失败；同名时抛 FileAlreadyExistsException，由控制器转 409
     */
    FolderIndex.Crumb createFolder(String folderId, String requested) throws IOException {
        // 与上传共用同一套名称校验，避免两套标准出现绕过。
        String name = checkedName(requested);
        // destination 内部会 canWrite + directory 双重校验，保证新目录只落在可写子树内；
        // Files.createDirectory 遇同名抛 FileAlreadyExistsException（控制器转 409）。
        Path created = Files.createDirectory(destination(folderId, name));
        // 把新建目录相对根的路径与修改时间登记进扫描索引，无需等全量扫描即可见。
        String relative = files.root().relativize(created).toString();
        scan.registerFolder(relative, Files.getLastModifiedTime(created).toMillis());
        return folders.findPath(relative).map(folder -> new FolderIndex.Crumb(folder.id(), folder.name()))
                .orElseThrow();
    }

    /**
     * 把上传/新建的目标解析为媒体库内绝对路径，是「用户可控字符串 → 磁盘路径」的唯一收口。
     * 先按 id 取目录记录、再经 canWrite 校验可写范围、最后 directory 做真实路径校验并 resolve
     * 过滤后的文件名；name 会再经 checkedName 过滤一次，防止调用方漏校。
     * @param folderId 目标文件夹索引 id
     * @param name 文件名
     * @return 可安全用于创建/硬链接的绝对路径
     * @throws ResponseStatusException 目录不在可写范围 403 / 目录不可用 404 / 名称非法 400
     * @throws IOException 真实路径解析失败
     */
    Path destination(String folderId, String name) throws IOException {
        FolderIndex.Folder folder = folder(folderId);
        // 越权前置：不在可写子树内的目录只提供浏览、播放与下载，禁止作为落点。
        if (!canWrite(folder)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "此文件夹只提供浏览、播放和下载。");
        }
        return directory(folder).resolve(checkedName(name));
    }

    /**
     * 定位（必要时创建）tus 上传暂存目录：可写子树下的 WORK_DIR，返回其真实绝对路径。
     * 未设置 write_path 直接 403；WORK_DIR 必须真实存在且 toRealPath 与自身相等，
     * 以此排除它被替换成指向库外的符号链接/junction。
     * @return 上传分片与发布前 .part 文件所在的暂存目录
     * @throws ResponseStatusException 未设可写文件夹 403 / write_path 无对应目录或暂存目录异常 404
     * @throws IOException 目录创建或真实路径解析失败
     */
    Path uploadStorage() throws IOException {
        // 没有 write_path 就没有合法落点，要求管理员先「设为可写文件夹」。
        String writable = owners.find().map(OwnerStore.Owner::writePath).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.FORBIDDEN, "请先设置可写文件夹。"));
        // 把 write_path 反查成索引记录，再走 directory 做真实路径校验。
        FolderIndex.Folder folder = folders.findPath(writable).orElseThrow(StorageService::unavailable);
        Path parent = directory(folder);
        // 暂存目录固定挂在可写子树、与成品同卷——这是发布能用 NTFS 硬链接的前提。
        Path stage = parent.resolve(WORK_DIR);
        Files.createDirectories(stage);
        // 二次确认暂存目录不是软链：toRealPath 不等于自身说明被重定向，拒绝以免写到库外。
        if (!stage.toRealPath().equals(stage)) {
            throw unavailable();
        }
        return stage;
    }

    /**
     * 把目录索引记录解析为安全的真实绝对路径，是防路径越权的核心。
     * 四重校验：normalize 消除 .. 后 startsWith(root) 确认未逃出媒体库、isDirectory 确认真是目录、
     * toRealPath 与 normalize 结果自比较以解析符号链接/junction 并排除被重定向到库外。
     * @param folder 目录索引记录
     * @return 通过全部校验的绝对路径
     * @throws ResponseStatusException 任一校验不通过统一返回 404（「该文件夹不可用」）
     * @throws IOException isDirectory / toRealPath 等文件系统访问失败
     */
    Path directory(FolderIndex.Folder folder) throws IOException {
        Path root = files.root();
        // normalize 先折叠 ..，startsWith(root) 保证折叠后仍在库内；
        // isDirectory 与 toRealPath 相等校验分别排除「不是目录」和「被链接指到库外」。
        Path expected = root.resolve(folder.relativePath()).normalize();
        if (!expected.startsWith(root) || !Files.isDirectory(expected) || !expected.equals(expected.toRealPath())) {
            throw unavailable();
        }
        return expected;
    }

    /**
     * 按索引 id 取目录记录，取不到统一返回 404。
     * @param id 目录索引 id
     * @return 对应的 Folder 记录
     * @throws ResponseStatusException id 不存在时返回 404
     */
    FolderIndex.Folder folder(String id) {
        return folders.find(id).orElseThrow(StorageService::unavailable);
    }

    /**
     * 把媒体库内绝对路径转成相对根的路径字符串，供登记索引使用。
     * @param path 已通过 directory 校验、位于媒体库内的绝对路径
     * @return 相对媒体库根的路径
     * @throws IOException 读取根路径失败
     */
    String relative(Path path) throws IOException {
        return files.root().relativize(path).toString();
    }

    /**
     * 校验用户提供的文件/文件夹名，拒绝一切在 Windows 上会导致路径语义错乱或创建失败的名字。
     * 规则：非空、去空白后不变（禁首尾空格）、长度不超过 240、不以点结尾、不含 FORBIDDEN 字符、
     * 不匹配 DEVICE 保留设备名、且不等于 WORK_DIR。首尾空白会改变实际名称，点结尾与设备名在
     * Windows 上无法作为普通条目，WORK_DIR 冲突会破坏上传暂存区，故全部拒绝。
     * @param name 原始名称，可为 null
     * @return 通过校验的原名称（不做改写，保证解析幂等）
     * @throws ResponseStatusException 任一规则不通过返回 400
     */
    static String checkedName(String name) {
        // 240 字符上限为单级名称留余量，避免与完整路径长度限制叠加后越界；
        // strip 相等性专门拦首尾空白，其余条件各挡一类 Windows 命名陷阱。
        if (name == null || name.isBlank() || name.length() > 240 || !name.equals(name.strip())
                || name.endsWith(".") || FORBIDDEN.matcher(name).find() || DEVICE.matcher(name).matches()
                || name.toLowerCase(Locale.ROOT).equals(WORK_DIR)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "文件名或文件夹名称无效。");
        }
        return name;
    }

    /**
     * 统一的「目录/索引不可用」404 异常工厂，避免各处重复构造且对外文案一致。
     * @return 状态为 404 的 ResponseStatusException
     */
    private static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "该文件夹不可用。");
    }
}
