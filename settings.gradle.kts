rootProject.name = "tender"

// The card provider simulator tender is tested against, run as its own container.
include("simulator")

// A dependency-free sample of how a merchant verifies tender's webhook signatures.
include("verifier")
