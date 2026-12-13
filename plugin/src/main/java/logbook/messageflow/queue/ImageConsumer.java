package logbook.messageflow.queue;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import jakarta.json.JsonObject;
import logbook.messageflow.cache.CacheHolder;
import logbook.messageflow.config.MessageFlowConfig;
import logbook.messageflow.util.ProxyHttpClient;
import logbook.messageflow.util.RequestUri;

public class ImageConsumer extends BaseConsumer {

    private static final Logger logger = LogManager.getLogger(ImageConsumer.class);

    public ImageConsumer(PayloadQueue queue, QueueName queueName) {
        super(queue, queueName);
    }

    @Override
    protected String expectedMethod() {
        return "GET";
    }

    @Override
    protected String uriPrefix() {
        return RequestUri.RESOURCE_PREFIX;
    }

    @Override
    protected String label() {
        return "Image";
    }

    @Override
    protected String responseContentType() {
        return "image/png";
    }

    @Override
    protected byte[] decodeResponseBody(String responseBody) {
        // Chrome拡張は画像をBase64で送ってくる
        return Base64.getDecoder().decode(responseBody);
    }

    @Override
    protected void sendViaProxy(JsonObject json, String uri, String responseBody) throws Exception {
        String hashKey = newCacheKey();
        CacheHolder<String, String> cacheHolder = CacheHolder.getInstance(QueueName.IMAGE);
        cacheHolder.put(hashKey, responseBody);

        MessageFlowConfig config = MessageFlowConfig.getInstance();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("User-Agent", hashKey);
        headers.put("Origin", config.getKoukainissikaiMessageFlowOrigin());
        headers.put("Host", config.getKoukainissikaiMessageFlowHost());
        headers.put("Proxy-Connection", "keep-alive");
        headers.put("x-koukainissikai", hashKey);
        headers.put("x-koukainissikai-sendtype", "image");
        headers.put("x-koukainissikai-receivedat", getJsonToString(json, "receivedTime"));
        headers.put("x-koukainissikai-requestat", String.valueOf(System.currentTimeMillis()));

        byte[] response = ProxyHttpClient.getAsBytes(uri, headers);
        if (logger.isDebugEnabled() && response != null) {
            logger.debug("response size : " + response.length);
        }
    }
}
