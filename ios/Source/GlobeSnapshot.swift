import Foundation
import Security

// Share only a camera and projected pixels. No log records or contact identifiers.
struct GlobeSnapshot: Codable, Equatable {
  static let kind = "ConduitContactEarth"
  var latitude: Double
  var longitude: Double
  var mapped = 0
  var dots = [UInt16]()
  var camera: GlobeCamera { GlobeCamera(latitude: latitude, longitude: longitude) }

  private static var query: [String: Any]? {
    guard let group = Bundle.main.object(forInfoDictionaryKey: "GlobeGroup") as? String else { return nil }
    return [kSecClass as String: kSecClassGenericPassword, kSecAttrAccessGroup as String: group,
            kSecAttrService as String: kind, kSecAttrAccount as String: "view"]
  }
  static func read() -> GlobeSnapshot? {
    guard var q = query else { return nil }
    q[kSecReturnData as String] = true
    var result: CFTypeRef?
    guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
          let data = result as? Data else { return nil }
    return try? PropertyListDecoder().decode(Self.self, from: data)
  }
  #if !WIDGET_EXTENSION
  static func store(_ view: GlobeSnapshot?) -> Bool {
    guard var q = query else { return false }
    guard let view else { return SecItemDelete(q as CFDictionary) == errSecSuccess }
    guard view != read(), let data = try? PropertyListEncoder().encode(view) else { return false }
    let values: [String: Any] = [kSecValueData as String: data,
      kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
    let result = SecItemUpdate(q as CFDictionary, values as CFDictionary)
    if result != errSecItemNotFound { return result == errSecSuccess }
    q.merge(values) { _, new in new }
    return SecItemAdd(q as CFDictionary, nil) == errSecSuccess
  }
  #endif
}
