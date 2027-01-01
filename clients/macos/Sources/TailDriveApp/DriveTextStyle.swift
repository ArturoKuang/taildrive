import SwiftUI

/// Opaque inks keep small labels legible on the window and popover surfaces.
enum DriveTextStyle: ShapeStyle {
    case metadata, failure, retrying

    func resolve(in environment: EnvironmentValues) -> Color {
        let dark = environment.colorScheme == .dark
        switch self {
        case .metadata:
            if environment.colorSchemeContrast == .increased { return .primary }
            return dark
                ? Color(red: 199/255, green: 199/255, blue: 207/255)
                : Color(red: 82/255, green: 82/255, blue: 91/255)
        case .failure:
            return dark
                ? Color(red: 1, green: 173/255, blue: 168/255)
                : Color(red: 153/255, green: 27/255, blue: 27/255)
        case .retrying:
            return dark
                ? Color(red: 1, green: 209/255, blue: 134/255)
                : Color(red: 133/255, green: 64/255, blue: 12/255)
        }
    }
}
