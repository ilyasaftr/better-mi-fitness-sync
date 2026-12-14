import SwiftUI
import Lottie

/// Animated Coach Bara via Lottie (Apache-2.0). Falls back to PNG if the
/// animation file is missing from the bundle.
struct CoachBaraLottieView: View {
    var emotion: String
    var size: CGFloat = 84

    var body: some View {
        Group {
            if Bundle.main.url(forResource: "coach_bara_\(emotion)", withExtension: "json") != nil {
                LottieView(animation: .named("coach_bara_\(emotion)"))
                    .playing(loopMode: .loop)
            } else {
                Image(fallbackImage).resizable().scaledToFit()
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }

    private var fallbackImage: String {
        switch emotion {
        case "celebrate", "happy": return "coach_bara_celebrate"
        case "sleepy", "calm": return "coach_bara_sleep"
        case "encourage": return "coach_bara_run"
        default: return "coach_bara_flex"
        }
    }
}
