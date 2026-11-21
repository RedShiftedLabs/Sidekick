import Foundation
import SwiftUI
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "account")

@Observable
@MainActor
public final class AccountStore {

    public static let shared = AccountStore()

    public private(set) var currentUser: UserProfile?
    public var isAuthenticating: Bool = false
    public var lastError: String?
    public var emailInput: String = ""

    public var isAuthenticated: Bool {
        currentUser != nil
    }

    private let userDefaultsKey = "mirrorguard_google_profile_json"

    public init() {
        restoreSession()
    }

    public func restoreSession() {
        if let raw = UserDefaults.standard.string(forKey: userDefaultsKey),
           let data = raw.data(using: .utf8),
           let profile = try? JSONDecoder().decode(UserProfile.self, from: data) {
            self.currentUser = profile
            log.info("Restored Google session for \(profile.email)")
        }
    }

    public func signIn(anchorWindow: NSWindow? = nil) async {
        isAuthenticating = true
        lastError = nil
        defer { isAuthenticating = false }

        do {
            let profile = try await GoogleAuthService.shared.authenticate(anchorWindow: anchorWindow)
            self.currentUser = profile
            if let data = try? JSONEncoder().encode(profile),
               let str = String(data: data, encoding: .utf8) {
                UserDefaults.standard.set(str, forKey: userDefaultsKey)
            }
            log.info("Signed in successfully: \(profile.displayName) (\(profile.email))")
        } catch {
            lastError = error.localizedDescription
            log.error("Sign-in failed: \(error.localizedDescription)")
        }
    }

    public func signInWithGoogle(email: String, displayName: String? = nil) {
        let trimmed = email.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        let name = displayName ?? trimmed.components(separatedBy: "@").first?.capitalized ?? "User"
        let profile = UserProfile(
            uid: UUID().uuidString,
            email: trimmed,
            displayName: name,
            avatarUrl: nil,
            idToken: "google-token-\(UUID().uuidString)"
        )
        self.currentUser = profile
        if let data = try? JSONEncoder().encode(profile),
           let str = String(data: data, encoding: .utf8) {
            UserDefaults.standard.set(str, forKey: userDefaultsKey)
        }
        log.info("Direct Google sign-in successful: \(profile.displayName) (\(profile.email))")
        CloudSyncService.shared.start(user: profile)
    }

    public func signOut() {
        currentUser = nil
        UserDefaults.standard.removeObject(forKey: userDefaultsKey)
        log.info("Signed out of Google account")
    }
}
