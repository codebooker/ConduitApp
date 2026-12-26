import Foundation

struct DedicatedNode: Codable, Equatable {
  let number: String, password: String
  var valid: Bool {
    number.wholeMatch(of: /[1-9][0-9]{3,6}/) != nil && (1...128).contains(password.utf16.count)
  }
}
