package cn.travelcopilot;

/** 私有工具结果对象边界；key由服务端生成，字节上限由实现校验，失败不得返回空结果。 */
interface ToolResultObjects {
    int MAX_BYTES = 2 * 1024 * 1024;

    /** 写入内容寻址的不可变对象；相同key和内容可重复写，返回代表已持久化。 */
    void put(String key, byte[] content);

    /** 读取完整对象，缺失、超过上限或依赖故障抛业务异常；调用方再校验摘要。 */
    byte[] read(String key);
}
