import SwiftUI

enum LogScope: String, CaseIterable { case all = "All", saved = "Saved", drafts = "Drafts" }

extension Contact {
  static let utcDay: Calendar = {
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = TimeZone(secondsFromGMT: 0)!
    return calendar
  }()
  private static let stamp: DateFormatter = {
    let format = DateFormatter()
    format.locale = Locale(identifier: "en_US_POSIX")
    format.timeZone = utcDay.timeZone
    format.dateFormat = "MMM d, yyyy  ·  HH:mm:ss 'UTC'"
    return format
  }()
  var logStamp: String { Self.stamp.string(from: when) }
  var bandLabel: String {
    guard let band else { return "Band unknown" }
    if band.isEmpty { return "No RF band" }
    let suffix = band.hasSuffix("CM") ? "cm" : band.hasSuffix("MM") ? "mm" : "m"
    return LogBand.options.contains(band) ? String(band.dropLast(suffix.count)) + " " + suffix : band
  }
  var channelLabel: String {
    let mode = logMode == "DSTAR" ? "D-STAR" : logMode
    let pieces = mode.isEmpty ? [destination, bandLabel] : [mode, destination, bandLabel]
    return pieces.joined(separator: "  ·  ")
  }
  var qrzLabel: String {
    if qrzQueue != nil { return "QRZ queued" }
    switch qrzStatus {
    case "Uploaded": return "QRZ sent"
    case "Marked in QRZ by operator": return "QRZ marked"
    case nil, "No upload recorded": return "Saved"
    default: return "Check QRZ"
    }
  }
  var wrlLabel: String {
    if wrlQueue != nil { return "WRL queued" }
    switch wrlStatus {
    case "Verified": return "WRL synced"
    case nil: return (source == "Conduit iPhone" || source == "Conduit iPad") ? "WRL · Local only" : "WRL unknown"
    default: return "Check WRL"
    }
  }
}

struct ContactCard: View {
  let row: Contact
  let name: String?
  let draft: Bool
  var body: some View {
    VStack(alignment: .leading, spacing: 2) {
      HStack {
        Text(row.call + (name.map { "  ·  " + $0 } ?? "")).font(.headline).foregroundStyle(.white)
        Spacer(minLength: 2)
        Text(draft ? "Draft" : row.qrzLabel).font(.footnote.bold())
          .foregroundStyle(draft || row.qrzLabel == "Check QRZ" ? Color.orange : mint)
        Text("›").foregroundStyle(mint)
      }
      if !draft, let state = row.digiStatus { Text("DigiQSL · " + state).foregroundStyle(radioMuted) }
      Text(row.channelLabel).foregroundStyle(Color(red: 0.54, green: 0.8, blue: 1))
      ViewThatFits(in: .horizontal) {
        HStack {
          Text(row.logStamp).fixedSize()
          Spacer(minLength: 4)
          if !draft { Text(row.wrlLabel).fixedSize() }
        }
        VStack(alignment: .leading) {
          Text(row.logStamp)
          if !draft { Text(row.wrlLabel) }
        }
      }.foregroundStyle(radioMuted)
    }.font(.footnote).padding(.vertical, 6).padding(.horizontal, 11)
      .frame(maxWidth: .infinity, alignment: .leading)
      .background(card, in: RoundedRectangle(cornerRadius: 11)).contentShape(Rectangle())
  }
}

struct ContactFilters: View {
  @Binding var term: String
  @Binding var scope: LogScope
  @Binding var day: Date?
  let canExport: Bool
  let export: () -> Void
  @State private var picking = false
  var body: some View {
    VStack(spacing: 4) {
      HStack(spacing: 6) {
        RadioSearch(title: "Call, channel or status", text: $term)
        Button(day == nil ? "Date" : "Date •") { picking = true }
          .font(.callout.bold()).frame(minWidth: 70, minHeight: 48)
          .background(card, in: RoundedRectangle(cornerRadius: 14))
      }
      HStack(spacing: 4) {
        ForEach(LogScope.allCases, id: \.self) { option in
          Button {
            scope = option
          } label: {
            Text(option.rawValue).frame(maxWidth: .infinity, minHeight: 38)
              .foregroundStyle(scope == option ? mint : radioMuted)
              .background(scope == option ? mint.opacity(0.16) : Color.clear, in: RoundedRectangle(cornerRadius: 10))
              .frame(minHeight: 44).contentShape(Rectangle())
          }.accessibilityAddTraits(scope == option ? .isSelected : [])
        }
        Button("Export", action: export).frame(maxWidth: .infinity, minHeight: 44)
          .disabled(!canExport).accessibilityLabel("Export saved contacts")
      }.font(.subheadline.bold())
    }.sheet(isPresented: $picking) {
      NavigationStack {
        DatePicker("UTC day", selection: Binding(get: { day ?? Date() }, set: { day = $0 }),
                   displayedComponents: .date)
          .datePickerStyle(.graphical).environment(\.timeZone, Contact.utcDay.timeZone)
          .padding().navigationTitle("Contact date · UTC").navigationBarTitleDisplayMode(.inline)
          .toolbar {
            ToolbarItem(placement: .cancellationAction) { Button("All dates") { day = nil; picking = false } }
            ToolbarItem(placement: .confirmationAction) { Button("Done") { if day == nil { day = Date() }; picking = false } }
          }
      }.presentationDetents([.medium, .large])
    }
  }
}
