import CryptoKit
import Foundation

enum BleConstants {
    static let serviceUUID = "8E5A0001-4C2B-4D7E-9A11-6F3B2C1D0000"
    static let pairCharUUID = "8E5A0002-4C2B-4D7E-9A11-6F3B2C1D0000"
    static let commandCharUUID = "8E5A0003-4C2B-4D7E-9A11-6F3B2C1D0000"
    static let responseCharUUID = "8E5A0004-4C2B-4D7E-9A11-6F3B2C1D0000"

    static let msgPairStart: UInt8 = 0x10
    static let msgPairCommit: UInt8 = 0x11
    static let msgPairMacHello: UInt8 = 0x12
    static let msgPairReveal: UInt8 = 0x13
    static let msgPairOk: UInt8 = 0x14
    static let msgPairFail: UInt8 = 0x15

    static let msgGetChallenge: UInt8 = 0x20
    static let msgCmdStatus: UInt8 = 0x21
    static let msgCmdOn: UInt8 = 0x22
    static let msgCmdOff: UInt8 = 0x23
    static let msgCmdGetApCreds: UInt8 = 0x24
    static let msgCmdSetClip: UInt8 = 0x25
    static let msgCmdSetMacEndpoint: UInt8 = 0x26
    static let msgCmdStartMirror: UInt8 = 0x27
    static let msgCmdStopMirror: UInt8 = 0x28
    static let msgCmdStartWebcam: UInt8 = 0x29
    static let msgCmdStopWebcam: UInt8 = 0x2A

    static let msgRspChallenge: UInt8 = 0x30
    static let msgRspResult: UInt8 = 0x31
    static let msgRspError: UInt8 = 0x32
    static let msgRspEvent: UInt8 = 0x33
    static let msgRspApCreds: UInt8 = 0x34
    static let msgEvtClip: UInt8 = 0x35
    static let msgRspClipAck: UInt8 = 0x36

    static let clipDirPhoneToMac: UInt8 = 0x01
    static let clipDirMacToPhone: UInt8 = 0x02
    static let clipTtlMs: Int64 = 120_000
    static let maxClipBytesBle = 4096
    static let maxFutureSkewMs: Int64 = 30_000

    static let stateUnknown: UInt8 = 0
    static let stateOff: UInt8 = 1
    static let stateOn: UInt8 = 2
    static let stateTurningOn: UInt8 = 3
    static let stateTurningOff: UInt8 = 4
    static let stateHelperStopped: UInt8 = 5
    static let stateJoinMac: UInt8 = 6

    static let nonceLen = 16
    static let pubKeyX963Len = 65
    static let hashLen = 32
    static let keyLen = 32
}

enum BleFraming {
    private static let headerLen = 3

    static func split(msgId: UInt8, payload: Data, maxFrameSize: Int) -> [Data] {
        let chunkSize = max(17, maxFrameSize - headerLen)
        let total = max(1, (payload.count + chunkSize - 1) / chunkSize)
        var frames: [Data] = []
        frames.reserveCapacity(total)
        for i in 0..<total {
            let start = i * chunkSize
            let end = min(start + chunkSize, payload.count)
            var frame = Data()
            frame.reserveCapacity(headerLen + (end - start))
            frame.append(msgId)
            frame.append(UInt8(i))
            frame.append(UInt8(total))
            frame.append(payload.subdata(in: start..<end))
            frames.append(frame)
        }
        return frames
    }

    final class Reassembler {
        private var currentMsgId: Int = -1
        private var totalChunks: Int = 0
        private var chunks: [Int: Data] = [:]

        func accept(_ frame: Data) -> Data? {
            guard frame.count >= headerLen else { return nil }
            let msgId = Int(frame[frame.startIndex])
            let idx = Int(frame[frame.startIndex + 1])
            let total = Int(frame[frame.startIndex + 2])
            guard total > 0 && idx < total else { return nil }

            if msgId != currentMsgId || total != totalChunks {
                currentMsgId = msgId
                totalChunks = total
                chunks.removeAll(keepingCapacity: true)
            }
            chunks[idx] = frame.subdata(in: (frame.startIndex + headerLen)..<frame.endIndex)
            guard chunks.count == totalChunks else { return nil }

            var out = Data()
            for i in 0..<totalChunks {
                guard let part = chunks[i] else { return nil }
                out.append(part)
            }
            reset()
            return out
        }

        func reset() {
            currentMsgId = -1
            totalChunks = 0
            chunks.removeAll()
        }
    }
}

enum BleCrypto {
    static func randomBytes(_ count: Int) -> Data {
        var bytes = [UInt8](repeating: 0, count: count)
        let status = SecRandomCopyBytes(kSecRandomDefault, count, &bytes)
        precondition(status == errSecSuccess, "SecRandomCopyBytes failed")
        return Data(bytes)
    }

    static func sha256(_ parts: Data...) -> Data {
        var hasher = SHA256()
        for p in parts { hasher.update(data: p) }
        return Data(hasher.finalize())
    }

    static func hmacSha256(key: Data, _ parts: Data...) -> Data {
        var mac = HMAC<SHA256>(key: SymmetricKey(data: key))
        for p in parts { mac.update(data: p) }
        return Data(mac.finalize())
    }

    static func constantTimeEquals(_ a: Data, _ b: Data) -> Bool {
        guard a.count == b.count else { return false }
        var diff: UInt8 = 0
        for (x, y) in zip(a, b) {
            diff |= (x ^ y)
        }
        return diff == 0
    }

    static func computeCommit(pubPhone: Data, noncePhone: Data) -> Data {
        sha256(Data("IH-COMMIT-V1".utf8), pubPhone, noncePhone)
    }

    static func deriveDeviceKey(sharedSecret: Data, noncePhone: Data, nonceMac: Data) -> Data {
        let key = HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: sharedSecret),
            salt: noncePhone + nonceMac,
            info: Data("IH-KEY-V1".utf8),
            outputByteCount: 32
        )
        return key.withUnsafeBytes { Data($0) }
    }

    static func deriveSasCode(
        pubPhone: Data,
        noncePhone: Data,
        pubMac: Data,
        nonceMac: Data,
        sharedSecret: Data
    ) -> String {
        let h = sha256(
            Data("IH-SAS-V1".utf8),
            pubPhone,
            noncePhone,
            pubMac,
            nonceMac,
            sharedSecret
        )
        let raw = h.prefix(4).reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        let num = raw & 0x7FFF_FFFF
        return String(format: "%06u", num % 1_000_000)
    }

    static func pairOkTag(
        deviceKey: Data,
        pubPhone: Data,
        noncePhone: Data,
        pubMac: Data,
        nonceMac: Data
    ) -> Data {
        hmacSha256(
            key: deviceKey,
            Data("IH-PAIR-OK-P".utf8),
            pubPhone,
            noncePhone,
            pubMac,
            nonceMac
        )
    }

    static func commandTag(deviceKey: Data, cmd: UInt8, counterBe: Data, challenge: Data) -> Data {
        hmacSha256(key: deviceKey, Data("IH-CMD-V1".utf8), Data([cmd]), counterBe, challenge)
    }

    static func macEndpointTag(
        deviceKey: Data,
        counterBe: Data,
        challenge: Data,
        portBe: Data,
        hostLen: UInt8,
        hostBytes: Data
    ) -> Data {
        hmacSha256(
            key: deviceKey,
            Data("IH-MAC-EP-V1".utf8),
            counterBe,
            challenge,
            portBe,
            Data([hostLen]),
            hostBytes
        )
    }

    static func responseTag(
        deviceKey: Data,
        state: UInt8,
        errBe: Data,
        challenge: Data,
        msgLen: UInt8,
        msgBytes: Data
    ) -> Data {
        hmacSha256(
            key: deviceKey,
            Data("IH-RSP-V1".utf8),
            Data([state]),
            errBe,
            challenge,
            Data([msgLen]),
            msgBytes
        )
    }

    static func eventTag(
        deviceKey: Data,
        state: UInt8,
        seqBe: Data,
        msgLen: UInt8,
        msgBytes: Data
    ) -> Data {
        hmacSha256(
            key: deviceKey,
            Data("IH-EVT-V1".utf8),
            Data([state]),
            seqBe,
            Data([msgLen]),
            msgBytes
        )
    }

    static let gcmNonceLen = 12
    static let gcmTagLen = 16

    /// Separate AES-256-GCM key derived from the pairing key for hotspot credentials.
    static func deriveApCredsKey(deviceKey: Data) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: deviceKey),
            salt: Data("IH-CREDS-SALT-V1".utf8),
            info: Data("IH-AP-CREDS-KEY-V1".utf8),
            outputByteCount: 32
        )
    }

    /// Separate AES-256-GCM key derived from the pairing key for clipboard sync.
    static func deriveClipKey(deviceKey: Data) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(
            inputKeyMaterial: SymmetricKey(data: deviceKey),
            salt: Data("IH-CLIP-SALT-V1".utf8),
            info: Data("IH-CLIP-KEY-V1".utf8),
            outputByteCount: 32
        )
    }

    static func encryptAesGcm(key: SymmetricKey, plaintext: Data, aad: Data) throws -> (nonce: Data, ctAndTag: Data) {
        let nonceBytes = randomBytes(gcmNonceLen)
        let nonce = try AES.GCM.Nonce(data: nonceBytes)
        let sealed = try AES.GCM.seal(plaintext, using: key, nonce: nonce, authenticating: aad)
        var ctAndTag = Data(sealed.ciphertext)
        ctAndTag.append(sealed.tag)
        return (nonceBytes, ctAndTag)
    }

    static func decryptAesGcm(key: SymmetricKey, nonce: Data, ctAndTag: Data, aad: Data) throws -> Data {
        guard nonce.count == gcmNonceLen, ctAndTag.count >= gcmTagLen else {
            throw CryptoKitError.incorrectParameterSize
        }
        let splitIdx = ctAndTag.endIndex - gcmTagLen
        let ciphertext = ctAndTag[ctAndTag.startIndex..<splitIdx]
        let tag = ctAndTag[splitIdx..<ctAndTag.endIndex]
        let sealedBox = try AES.GCM.SealedBox(
            nonce: AES.GCM.Nonce(data: nonce),
            ciphertext: ciphertext,
            tag: tag
        )
        return try AES.GCM.open(sealedBox, using: key, authenticating: aad)
    }

    static func int64ToBe(_ value: Int64) -> Data {
        var big = value.bigEndian
        return Data(bytes: &big, count: 8)
    }

    static func beToInt64(_ data: Data) -> Int64 {
        Int64(bitPattern: beToUInt64(data))
    }

    static func uint64ToBe(_ value: UInt64) -> Data {
        var big = value.bigEndian
        return Data(bytes: &big, count: 8)
    }

    static func beToUInt64(_ data: Data) -> UInt64 {
        data.reduce(UInt64(0)) { ($0 << 8) | UInt64($1) }
    }

    static func beToInt32(_ data: Data) -> Int32 {
        let u = data.reduce(UInt32(0)) { ($0 << 8) | UInt32($1) }
        return Int32(bitPattern: u)
    }
}
