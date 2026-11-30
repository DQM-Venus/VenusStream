package com.venus.stream.media;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipFile;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import com.venus.stream.media.ReaderContent.Archive;
import com.venus.stream.media.ReaderContent.Entry;

/**
 * 把 EPUB 当作漫画包解析：沿着 spine 声明的默认阅读顺序提取图片页，并把结果包装成
 * {@link ReaderContent.Archive}，从而完全复用既有的漫画页接口与阅读进度机制。
 *
 * <p>架构位置：由 {@link ReaderContent#readArchive} 在识别到 {@code epub} 格式时调用。
 * 本类只负责「解析出有序图片页」，磁盘路径校验、Zip Slip 防护、字节上限与缓存仍由 ReaderContent 负责；
 * 生成的 {@link Entry} 使用与 ZIP 漫画一致的稳定 UUID，因此前端与安卓端无需感知 EPUB 的存在。
 *
 * <p>设计取舍：EPUB 的 manifest 里既有 XHTML 文档也有 SVG 页面，图片可能由 {@code img/@src} 或
 * {@code image/@xlink:href} 引用，因此必须按文档递归收集；同一张图可在多页复用，页码参与 ID 计算以区分位置。
 *
 * <p>安全约束：XML 解析全程禁用外部 DTD、外部实体与 Schema 访问，并限制单文档/累计文档字节数与最大页数，
 * 防止恶意 EPUB 造成 XXE、实体膨胀或内存耗尽。所有路径经 {@link #resolve} 折叠后只用于查找已验证的包内条目。
 */
final class EpubComic {
    /** 单个 XML 文档的读取上限（2 MiB），防止单个巨型 XHTML 撑爆内存。 */
    private static final int MAX_XML_BYTES = 2 * 1024 * 1024;
    /** 一次解析中所有 XML 文档累计读取上限（64 MiB），防止多文档叠加耗尽内存。 */
    private static final int MAX_TOTAL_XML_BYTES = 64 * 1024 * 1024;
    /** 漫画页上限；超过即拒绝，避免生成海量 Entry 与 UUID。 */
    private static final int MAX_PAGES = 10_000;
    /** SVG 1.x 的 xlink 命名空间，用于读取 {@code image} 元素的 {@code xlink:href}。 */
    private static final String XLINK = "http://www.w3.org/1999/xlink";

    /** 当前 EPUB 压缩包，仅用于按路径读取 XML 文档内容。 */
    private final ZipFile zip;
    /** 已按安全策略配置好的 XML 解析器；复用同一个实例解析 container.xml、OPF 与各个 XHTML/SVG。 */
    private final DocumentBuilder xml;
    /** 包内文件索引：路径 → 条目，只收录非文件夹条目，供图片查找与 XML 存在性校验。 */
    private final Map<String, Entry> files = new HashMap<>();
    /** 按阅读顺序收集的漫画图片页，最终作为 Archive 的 pages 返回。 */
    private final List<Entry> pages = new ArrayList<>();
    /** 剩余可读取的 XML 字节预算，跨所有文档共享，实现累计上限。 */
    private int remainingXmlBytes = MAX_TOTAL_XML_BYTES;

    /**
     * 建立包内文件索引并初始化「安全」的 XML 解析器。
     *
     * <p>传入的 entries 已经过 ReaderContent 的 safePath 校验与去重，这里只按 kind 过滤掉文件夹，
     * 保留后续可能作为 XML 文档或图片读取的全部文件。
     *
     * @param zip EPUB 压缩包
     * @param entries 已经校验过的包内条目列表
     * @throws ParserConfigurationException 当前 JDK 不支持所需的安全解析特性时抛出，视为服务端配置错误
     */
    private EpubComic(ZipFile zip, List<Entry> entries) throws ParserConfigurationException {
        this.zip = zip;
        // 只索引实际文件：文件夹条目既不作为 XML 文档也不作为图片，留着反而会掩盖路径冲突。
        for (Entry entry : entries) {
            if (!entry.kind().equals("folder")) files.put(entry.path(), entry);
        }

        // 旧版 XHTML 可以声明 DOCTYPE，但解析器不会加载外部 DTD 或展开外部实体。
        // FEATURE_SECURE_PROCESSING 打开 JDK 的内建限制；把 DTD/Schema 的外部访问地址设为空串，
        // 等价于禁止解析器发起任何网络或本地文件请求，从根上阻断 XXE 与 SSRF。
        var factory = DocumentBuilderFactory.newDefaultNSInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        // 限制元素嵌套深度，防「深度嵌套」型 XML 炸弹导致栈溢出。
        factory.setAttribute("jdk.xml.maxElementDepth", 128);
        // 即便文档声明了 DOCTYPE，也不去加载外部 DTD；三种实体开关分别关掉外部通用实体、
        // 外部参数实体与实体引用展开，避免「 billion laughs 」式实体膨胀。
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setExpandEntityReferences(false);
        xml = factory.newDocumentBuilder();
        // 用 DefaultHandler 吞掉 DTD 校验警告与可恢复错误：EPUB 生态里的 XHTML 常不严谨，
        // 只要 DOM 结构可读就继续，避免因无关告警把整本漫画判为损坏。
        xml.setErrorHandler(new DefaultHandler());
    }

    /**
     * 解析入口：把 EPUB 压缩包转换为可用于阅读器接口的 Archive。
     *
     * <p>解析器初始化失败属于服务端能力问题（而非用户文件问题），因此抛 IllegalStateException；
     * 文件本身损坏、缺文档、路径非法等则统一由 {@link #invalid} 转成 422，交由 Controller 返回客户端。
     *
     * @param zip EPUB 压缩包（由调用方负责关闭）
     * @param encoding 由 ZipFile 探测出的条目名编码，写回 Archive 供后续按同名方式查找条目
     * @param entries 已校验过的包内条目
     * @return 按阅读顺序排列的漫画页与封面信息
     * @throws IOException 读取或解析包内 XML 失败
     */
    static Archive read(ZipFile zip, Charset encoding, List<Entry> entries) throws IOException {
        EpubComic comic;
        try {
            comic = new EpubComic(zip, entries);
        } catch (ParserConfigurationException exception) {
            throw new IllegalStateException("无法初始化 EPUB 文档解析器。", exception);
        }
        return comic.read(encoding);
    }

    /**
     * 按 OPF 包文档的 manifest 与 spine 构建有序图片页列表。
     *
     * <p>流程：META-INF/container.xml 找到 rootfile 的 full-path → 解析 OPF → manifest 建立 id→资源映射
     * 并挑选封面 → spine 按 linear 顺序遍历。XHTML/SVG 页要继续解析其中的 img/image 引用，其它媒体类型
     * （通常是直接的图片条目）则直接作为一页。
     *
     * @param encoding 条目名编码
     * @return 含有序图片页与封面的 Archive
     * @throws IOException 文档缺失、损坏、超出字节/页数上限
     */
    private Archive read(Charset encoding) throws IOException {
        // container.xml 是 EPUB 的固定入口，其中的 rootfile/@full-path 指向 OPF 包文档。
        Element container = document("META-INF/container.xml");
        Element rootFile = first(container, "rootfile");
        // OPF 里的路径相对包根，必须经 resolve 折叠点段后再用于查找包内条目。
        String packagePath = resolve("", rootFile.getAttribute("full-path"));
        Element book = document(packagePath);

        // manifest 把 id 映射到真实路径与媒体类型；spine 的 itemref 只给 idref，必须经这张表间接寻址。
        Map<String, Resource> resources = new HashMap<>();
        Entry cover = null;
        NodeList items = first(book, "manifest").getElementsByTagNameNS("*", "item");
        for (int i = 0, size = items.getLength(); i < size; i++) {
            Element item = (Element) items.item(i);
            String path = resolve(packagePath, item.getAttribute("href"));
            resources.put(item.getAttribute("id"), new Resource(path, item.getAttribute("media-type")));
            // EPUB 3 用 properties="cover-image" 声明封面；只取第一个，避免多个封面导致缩略图不稳定。
            if (cover == null && List.of(item.getAttribute("properties").split("\\s+")).contains("cover-image")) {
                cover = image(path);
            }
        }
        // EPUB 2 没有 properties 属性，退回到 metadata/meta[name=cover] 的老式声明。
        if (cover == null) cover = legacyCover(book, resources);

        // spine 决定「默认阅读顺序」，这是把 EPUB 当漫画看的关键：不按文件名排序而按作者声明的顺序。
        NodeList order = first(book, "spine").getElementsByTagNameNS("*", "itemref");
        for (int i = 0, size = order.getLength(); i < size; i++) {
            Element reference = (Element) order.item(i);
            // linear=no 表示非主线内容（如目录页、插图说明），按规范应跳过。
            if (reference.getAttribute("linear").equals("no")) continue;
            Resource resource = resources.get(reference.getAttribute("idref"));
            // 悬空引用属于文件自身错误，直接拒绝而不是静默跳页，避免进度与内容错位。
            if (resource == null) throw invalid("EPUB 阅读顺序引用了不存在的条目。");
            // resolve 无法解析的 href 会得到 null，此时忽略该资源。
            if (resource.path() == null) continue;
            switch (resource.type()) {
                // XHTML/SVG 不是图片本身，需要继续解析文档内部引用的图片。
                case "application/xhtml+xml", "image/svg+xml" -> addDocumentImages(resource.path());
                default -> addPage(image(resource.path()));
            }
        }
        // 一页都没有说明这不是可阅读的漫画包，返回 422 而不是空列表。
        if (pages.isEmpty()) throw invalid("这个 EPUB 没有可读的漫画图片页。");
        List<Entry> ordered = List.copyOf(pages);
        // 封面缺失时用第一页兜底；byPath 也传 ordered，保证按 id 或按路径定位都指向同一批页。
        return new Archive(encoding, ordered, ordered, true, cover == null ? ordered.getFirst() : cover);
    }

    /**
     * EPUB 2 的封面声明方式：在 OPF 的 metadata 里找 {@code meta[name=cover]}，
     * 其 content 是 manifest 里的资源 id，再映射回真实图片路径。
     *
     * @param book OPF 包文档根元素
     * @param resources manifest 建立的 id→资源映射
     * @return 找到的封面图片条目，找不到返回 null（由调用方用首页兜底）
     */
    private Entry legacyCover(Element book, Map<String, Resource> resources) {
        NodeList metadata = book.getElementsByTagNameNS("*", "meta");
        for (int i = 0, size = metadata.getLength(); i < size; i++) {
            Element meta = (Element) metadata.item(i);
            if (meta.getAttribute("name").equals("cover")) {
                Resource resource = resources.get(meta.getAttribute("content"));
                if (resource != null) return image(resource.path());
            }
        }
        return null;
    }

    /**
     * 解析一个 XHTML/SVG 文档，收集其中 {@code img/@src} 与 {@code image/@xlink:href} 引用的图片，
     * 按文档出现顺序追加为漫画页。用 getElementsByTagNameNS("*", "*") 做深度遍历，兼容不规范的嵌套结构。
     *
     * @param path 该文档在包内的规范路径
     * @throws IOException 文档本身读取或解析失败
     */
    private void addDocumentImages(String path) throws IOException {
        NodeList elements = document(path).getElementsByTagNameNS("*", "*");
        for (int i = 0, size = elements.getLength(); i < size; i++) {
            Element element = (Element) elements.item(i);
            // XHTML 图片用 src；SVG 的 image 元素可能用无命名空间的 href，也可能用 xlink:href。
            String href = switch (element.getLocalName()) {
                case "img" -> element.getAttribute("src");
                case "image" -> element.hasAttribute("href") ? element.getAttribute("href")
                        : element.getAttributeNS(XLINK, "href");
                default -> "";
            };
            // 相对路径以「当前文档」为基准解析，空白引用直接忽略。
            if (!href.isBlank()) addPage(image(resolve(path, href)));
        }
    }

    /**
     * 追加一页图片。非图片资源与解析失败的路径返回 null，静默跳过，不中断整本漫画。
     *
     * <p>ID 用「页码 + 资源路径」做 UUID v3 风格的稳定哈希：同一张图出现在不同页会生成不同 ID，
     * 从而让阅读进度按页区分；同一文件重复扫描又得到相同 ID，进度不会漂移。
     *
     * @param image 待追加的图片条目，可为 null
     */
    private void addPage(Entry image) {
        if (image == null) return;
        if (pages.size() == MAX_PAGES) throw invalid("EPUB 漫画页数过多，无法打开。");
        // 同一张图可以出现在不同页，页码和资源路径共同标识进度位置。
        String key = pages.size() + ":" + image.path();
        String id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
        pages.add(new Entry(id, image.path(), image.name(), image.kind(), image.sizeBytes()));
    }

    /**
     * 按规范路径查找包内文件，并确认它确实被 ReaderContent 判定为图片。
     *
     * @param path 已经 resolve 过的包内路径
     * @return 图片条目；文件不存在或不是图片类型时返回 null
     */
    private Entry image(String path) {
        Entry entry = files.get(path);
        return entry != null && entry.kind().equals("image") ? entry : null;
    }

    /**
     * 读取并解析包内一个 XML/HTML 文档。
     *
     * <p>先用 ReaderContent.bounded 按「条目声明长度、单文档上限、剩余累计预算」三者最小值限流，
     * 再把读取字节数从累计预算中扣减，确保多个文档合计不会超过 MAX_TOTAL_XML_BYTES。
     * SAXException 统一转成 422，不把解析细节（可能含包内路径）泄漏给客户端。
     *
     * @param path 包内规范路径
     * @return 文档根元素
     * @throws IOException 条目缺失、超出字节上限或 XML 损坏
     */
    private Element document(String path) throws IOException {
        if (!files.containsKey(path)) throw invalid("EPUB 缺少阅读所需的文档。");
        var entry = zip.getEntry(path);
        try (var input = zip.getInputStream(entry)) {
            byte[] bytes = ReaderContent.bounded(input, entry.getSize(), Math.min(MAX_XML_BYTES, remainingXmlBytes),
                    "EPUB 文档内容过多，无法打开。");
            remainingXmlBytes -= bytes.length;
            return xml.parse(new ByteArrayInputStream(bytes)).getDocumentElement();
        } catch (SAXException exception) {
            throw invalid("EPUB 文档无法解析，文件可能已损坏或加密。");
        }
    }

    /**
     * 在给定元素下按本地名查找第一个后代元素；找不到就视为文件结构缺陷，返回 422。
     *
     * @param element 查找起点
     * @param name 元素的本地名（忽略命名空间前缀）
     * @return 第一个匹配的子元素
     */
    private static Element first(Element element, String name) {
        if (element.getElementsByTagNameNS("*", name).item(0) instanceof Element child) return child;
        throw invalid("EPUB 缺少阅读所需的目录信息。");
    }

    /**
     * 把 href 解析为相对「当前文档所在目录」的包内规范路径。
     *
     * <p>安全边界：拒绝绝对 URI、带 authority（如 {@code //host/...}）的引用、以 {@code /} 开头的根路径，
     * 这些都可能是试图跳出压缩包的写法。路径先折叠 {@code .} 与 {@code ..} 再去掉构造出的前导斜杠，
     * 结果只作为键去 files 中查找，绝不用来访问磁盘，因此不会造成 Zip Slip。
     * 空格先编码成 {@code %20} 再交给 URI 解析，兼容 OPF 中常见的未转义文件名。
     *
     * @param document 当前 XML 文档的包内路径；空串表示包根
     * @param href 待解析的引用
     * @return 规范化的包内路径；引用非法或解析失败时返回 null（调用方据此跳过该资源）
     */
    private static String resolve(String document, String href) {
        try {
            URI reference = new URI(href.strip().replace(" ", "%20"));
            String path = reference.getPath();
            if (reference.isAbsolute() || reference.getRawAuthority() != null || path == null ||
                    path.isEmpty() || path.startsWith("/")) return null;
            // 对解码后的路径折叠点段。调用方只会查找已验证的包内条目。
            URI base = new URI(null, null, "/" + document, null);
            return base.resolve(new URI(null, null, path, null)).normalize().getPath().substring(1);
        } catch (URISyntaxException exception) {
            return null;
        }
    }

    /**
     * 构造统一的 422 响应异常。EPUB 的各类内容缺陷都经这里转换，前端可据状态码提示「文件无法打开」。
     *
     * @param message 面向用户的中文原因
     * @return 供 Controller 直接抛出的响应异常
     */
    private static ResponseStatusException invalid(String message) {
        return ReaderContent.error(HttpStatus.UNPROCESSABLE_CONTENT, message);
    }

    /** manifest 中的一条资源：path 是解析后的包内路径（可能为 null），type 是 media-type。 */
    private record Resource(String path, String type) { }
}
