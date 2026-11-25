import ADHDCore
import SwiftUI

/// Intense-only picker (no preselection for a new alarm, preview only on tap) and an "Arm this alarm" review for EVERY new alarm or change.
struct SetupView: View {
  @Environment(\.dismiss) private var dismiss
  @StateObject private var preview = SoundPreview()
  @State private var time: Date
  @State private var days: Set<Int>
  @State private var soundID: String?
  @State private var followUps: Bool
  @State private var busy = false
  @State private var error: String?

  private let existing: Schedule?
  private static let dayNames = [(1, "Sun"), (2, "Mon"), (3, "Tue"), (4, "Wed"), (5, "Thu"), (6, "Fri"), (7, "Sat")]

  init(existing: Schedule?, seed: (hour: Int, minute: Int)?) {
    self.existing = existing
    let h = seed?.hour ?? existing?.hour ?? 7, m = seed?.minute ?? existing?.minute ?? 0
    _time = State(initialValue: Calendar.current.date(bySettingHour: h, minute: m, second: 0, of: Date()) ?? Date())
    _days = State(initialValue: Set(existing?.weekdays ?? Array(1...7)))
    _soundID = State(initialValue: existing?.sound.id) // nil for a new alarm: nothing preselected
    _followUps = State(initialValue: existing?.followUps ?? false) // opt-in, never assumed
  }

  private var hm: (Int, Int) { let c = Calendar.current.dateComponents([.hour, .minute], from: time); return (c.hour ?? 7, c.minute ?? 0) }
  private var chosen: SoundInfo? { SoundCatalog.all.first { $0.id == soundID } }
  private var canReview: Bool { !days.isEmpty && chosen != nil }

  var body: some View {
    NavigationStack {
      Form {
        Section("When") {
          DatePicker("Time", selection: $time, displayedComponents: .hourAndMinute)
          HStack {
            ForEach(Self.dayNames, id: \.0) { d in
              Button(d.1) { if days.contains(d.0) { days.remove(d.0) } else { days.insert(d.0) } }
                .buttonStyle(.bordered).tint(days.contains(d.0) ? .red : .gray).font(.caption)
            }
          }
          if days.isEmpty { Text("Pick at least one day.").foregroundStyle(.red).font(.footnote) }
        }
        Section {
          if SoundCatalog.all.isEmpty { Text("No sounds in this build.").foregroundStyle(.red) }
          ForEach(SoundCatalog.all) { s in
            HStack {
              Button { soundID = s.id } label: {
                HStack {
                  Image(systemName: soundID == s.id ? "largecircle.fill.circle" : "circle")
                  VStack(alignment: .leading) { Text(s.title); Text(s.blurb).font(.caption).foregroundStyle(.secondary) }
                }
              }.buttonStyle(.plain)
              Spacer()
              Button(preview.playing == s.id ? "Stop" : "Preview") { preview.toggle(s) }.buttonStyle(.bordered)
            }
          }
        } header: { Text("Sound (required)") } footer: { Text("All four are loud on purpose. Silent mode and Focus do not mute an alarm. Pick one.") }
        Section {
          Toggle("Repeat reminders until I check off", isOn: $followUps)
        } footer: { Text("Extra alarms about 30 s, 90 s, 3 min and 5 min after the first. Stop on the alarm silences this occurrence and cancels them. The next day's alarm stays.") }
        if let e = existing?.armError { Section { Text(e).foregroundStyle(.red) } }
      }
      .navigationTitle(existing == nil ? "New alarm" : "Change alarm")
      .toolbar {
        ToolbarItem(placement: .cancellationAction) { Button("Close") { preview.stop(); dismiss() } }
        ToolbarItem(placement: .confirmationAction) {
          NavigationLink("Review") { review }.disabled(!canReview)
        }
      }
    }
    .onDisappear { preview.stop() }
  }

  private var review: some View {
    let (h, m) = hm
    return Form {
      Section("You are about to arm") {
        LabeledContent("Time", value: String(format: "%02d:%02d", h, m))
        LabeledContent("Days", value: Self.dayNames.filter { days.contains($0.0) }.map(\.1).joined(separator: " "))
        LabeledContent("Sound", value: chosen?.title ?? "?")
        LabeledContent("Follow-ups", value: followUps ? "On (30 s, 90 s, 3 min, 5 min)" : "Off")
        LabeledContent("Stop", value: "Always available; ends that day's alert, task stays unchecked")
      }
      if let error { Section { Text(error).foregroundStyle(.red) } }
      Section {
        Button { Task { await arm() } } label: {
          HStack { Spacer(); if busy { ProgressView() } else { Text("Arm this alarm").bold() }; Spacer() }
        }.disabled(busy)
      } footer: { Text("Nothing is scheduled until you press this. If anything fails the alarm stays off and says why.") }
    }
    .navigationTitle("Review")
  }

  private func arm() async {
    guard let chosen else { return }
    busy = true; error = nil
    defer { busy = false }
    let (h, m) = hm
    do {
      let rev = try await Engine.shared.saveDraft(hour: h, minute: m, weekdays: Array(days), sound: chosen.choice, followUps: followUps)
      if let e = await Engine.shared.arm(rev: rev) { error = e } else { preview.stop(); dismiss() }
    } catch { self.error = "Could not save: \(error)" }
  }
}
