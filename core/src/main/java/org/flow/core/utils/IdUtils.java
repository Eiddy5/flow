package org.flow.core.utils;

import java.nio.charset.StandardCharsets;
import java.util.StringJoiner;
import java.util.UUID;

import com.devskiller.friendly_id.FriendlyId;
import com.google.common.hash.HashFunction;
import com.google.common.hash.Hashing;

import org.paas.common.util.StringUtil;

@SuppressWarnings({ "deprecation" })
abstract public class IdUtils {
    private static final HashFunction HASH_FUNCTION = Hashing.md5();
    private static final char ID_SEPARATOR = '_';

    /**
     * 生成新的全局唯一技术 ID，统一委托给公共库 {@link StringUtil#newId()}。
     *
     * @return 新生成的非空字符串技术 ID
     */
    public static String create() {
        return StringUtil.newId();
    }

    public static String from(String from) {
        return FriendlyId.toFriendlyId(
            UUID.nameUUIDFromBytes(
                HASH_FUNCTION.hashString(from, StandardCharsets.UTF_8).asBytes()
            )
        );
    }

    public static String fromParts(String... parts) {
        return fromPartsAndSeparator(ID_SEPARATOR, parts);
    }

    public static String fromPartsAndSeparator(char separator, String... parts) {
        StringJoiner sj = new StringJoiner(String.valueOf(separator));
        for (String str : parts) {
            if (str != null) {
                sj.add(str);
            }
        }
        return sj.toString();
    }
}
