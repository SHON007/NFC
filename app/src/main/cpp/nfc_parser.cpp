#include <jni.h>
#include <string>
#include <cstdio>
#include <cstring>

static std::string bytes_to_hex(const unsigned char* data, jsize len) {
    std::string out;
    char buf[4];
    for (jsize i = 0; i < len; ++i) {
        std::snprintf(buf, sizeof(buf), "%02X", data[i]);
        out += buf;
        if (i + 1 < len) out += " ";
    }
    return out;
}

static std::string extract_printable(const unsigned char* data, jsize len) {
    std::string out;
    for (jsize i = 0; i < len; ++i) {
        unsigned char c = data[i];
        if (c >= 0x20 && c <= 0x7E) {
            out.push_back(static_cast<char>(c));
        } else if (c == '\n' || c == '\r' || c == '\t') {
            out.push_back(' ');
        }
    }
    return out;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_example_nfckey_MainActivity_nativeParseNdefAndUid(JNIEnv* env, jobject /* thiz */, jbyteArray uidArr, jbyteArray ndefArr) {
    std::string report;
    report += "[JNI libnfc/libndef inspector]\n";

    if (uidArr != nullptr) {
        jsize uidLen = env->GetArrayLength(uidArr);
        jbyte* uidBytes = env->GetByteArrayElements(uidArr, nullptr);
        report += "UID bytes (" + std::to_string(uidLen) + "): " +
                  bytes_to_hex(reinterpret_cast<const unsigned char*>(uidBytes), uidLen) + "\n";
        env->ReleaseByteArrayElements(uidArr, uidBytes, JNI_ABORT);
    }

    if (ndefArr != nullptr) {
        jsize len = env->GetArrayLength(ndefArr);
        jbyte* raw = env->GetByteArrayElements(ndefArr, nullptr);
        const unsigned char* p = reinterpret_cast<const unsigned char*>(raw);
        report += "NDEF raw len: " + std::to_string(len) + "\n";

        jsize idx = 0;
        int recIdx = 0;
        while (idx < len) {
            unsigned char hdr = p[idx++];
            bool mb = (hdr & 0x80) != 0;
            bool me = (hdr & 0x40) != 0;
            bool cf = (hdr & 0x20) != 0;
            bool sr = (hdr & 0x10) != 0;
            bool il = (hdr & 0x08) != 0;
            unsigned char tnf = hdr & 0x07;

            if (idx >= len) break;
            unsigned char typeLen = p[idx++];

            unsigned int payloadLen = 0;
            if (sr) {
                if (idx >= len) break;
                payloadLen = p[idx++];
            } else {
                if (idx + 4 > len) break;
                payloadLen = (static_cast<unsigned int>(p[idx]) << 24) |
                             (static_cast<unsigned int>(p[idx + 1]) << 16) |
                             (static_cast<unsigned int>(p[idx + 2]) << 8) |
                             (static_cast<unsigned int>(p[idx + 3]));
                idx += 4;
            }

            unsigned char idLen = 0;
            if (il) {
                if (idx >= len) break;
                idLen = p[idx++];
            }

            if (idx + typeLen + idLen > static_cast<unsigned int>(len)) break;
            const unsigned char* typePtr = p + idx;
            idx += typeLen;
            idx += idLen;

            if (idx + static_cast<jsize>(payloadLen) > len) break;
            const unsigned char* payloadPtr = p + idx;
            idx += static_cast<jsize>(payloadLen);

            char lineBuf[256];
            std::snprintf(lineBuf, sizeof(lineBuf),
                          "Rec #%d TNF=%u MB=%d ME=%d CF=%d SR=%d IL=%d TLen=%u PLen=%u\n",
                          recIdx++, tnf, mb ? 1 : 0, me ? 1 : 0, cf ? 1 : 0,
                          sr ? 1 : 0, il ? 1 : 0, typeLen, payloadLen);
            report += lineBuf;

            if (typeLen > 0) {
                report += "  Type: " + extract_printable(typePtr, typeLen) +
                          " [" + bytes_to_hex(typePtr, typeLen) + "]\n";
            }
            if (payloadLen > 0) {
                jsize showLen = payloadLen > 64 ? 64 : static_cast<jsize>(payloadLen);
                report += "  ASCII: " + extract_printable(payloadPtr, showLen) + "\n";
                report += "  HEX:   " + bytes_to_hex(payloadPtr, showLen) + "\n";
            }
        }
        env->ReleaseByteArrayElements(ndefArr, raw, JNI_ABORT);
    } else {
        report += "NDEF raw: <none>\n";
    }

    return env->NewStringUTF(report.c_str());
}
