import SwiftUI

/// Shows live stdout/stderr from a running scrcpy process.
struct ConnectionLogView: View {
    let session: ConnectionSession

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 2) {
                    ForEach(session.logLines) { line in
                        Text(line.text)
                            .font(.system(.caption, design: .monospaced))
                            .foregroundStyle(line.isError ? .red : .primary)
                            .textSelection(.enabled)
                            .id(line.id)
                    }
                }
                .padding(12)
            }
            .background(.background.opacity(0.6))
            .frame(height: 180)
            .onChange(of: session.logLines.count) { _, _ in
                if let last = session.logLines.last {
                    proxy.scrollTo(last.id, anchor: .bottom)
                }
            }
            .onAppear {
                if let last = session.logLines.last {
                    proxy.scrollTo(last.id, anchor: .bottom)
                }
            }
        }
    }
}

/// Compact status strip for an active session.
struct ConnectionStatusView: View {
    let session: ConnectionSession

    var body: some View {
        HStack(spacing: 8) {
            if session.isRunning {
                ProgressView()
                    .scaleEffect(0.7)
                Text("Connected")
                    .font(.system(.subheadline, weight: .medium))
                    .foregroundStyle(.green)
            } else if let err = session.exitError {
                Image(systemName: "exclamationmark.triangle.fill")
                    .foregroundStyle(.orange)
                Text(err)
                    .font(.system(.subheadline))
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            } else {
                Image(systemName: "checkmark.circle.fill")
                    .foregroundStyle(.green)
                Text("Session ended")
                    .font(.system(.subheadline))
                    .foregroundStyle(.secondary)
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 10))
    }
}
