# Protobuf-lite reads each message's fields by name through reflection.
-keep class * extends com.google.protobuf.GeneratedMessageLite { <fields>; }
