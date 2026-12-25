// Shim for xtool (Linux) builds. The Linux toolchain's #Predicate macro plugin
// expands to `FoundationEssentials.…` (the open-source swift-foundation module
// name). On Apple platforms those declarations live in Foundation, so this
// module simply re-exports it.
@_exported import Foundation
