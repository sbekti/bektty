# ConnectBot sshlib registers its Ed25519 JCA provider with class names built from the
# provider's package (Ed25519Provider.setup), and the JCA creates them by reflection.
# Keep those names so R8 doesn't move or rename them. sshlib ships no R8 rules.
-keep class org.connectbot.sshlib.crypto.ed25519.Ed25519Provider
-keep class org.connectbot.sshlib.crypto.ed25519.Ed25519KeyFactory { <init>(); }
-keep class org.connectbot.sshlib.crypto.ed25519.Ed25519KeyPairGenerator { <init>(); }
