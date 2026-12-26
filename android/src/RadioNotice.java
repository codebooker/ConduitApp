package local.relay.voice;

/** Shared by setup and the offline guide. */
final class RadioNotice {
    static final String TITLE="Before you transmit";
    static final String LINKED="A repeater linked to your talkgroup or reflector can broadcast your voice over the air, even when you use only your phone.";
    static final String WARNING="Unauthorized transmission on U.S. amateur radio frequencies is illegal.";
    static final String RULE="To control a U.S. amateur station, you need a valid amateur radio license or recognized reciprocal authority. A call sign or DMR ID alone gives you no operating privileges.";
    static final String ADVICE="If you’re unsure, leave PTT alone. Turn on Listen only in Settings → Push to talk before connecting. Follow local rules and the network’s requirements.";
    static final String[] REFERENCES={
        "47 U.S.C. § 301 — Federal licensing law",
        "47 CFR § 97.5(a) — Station license",
        "47 CFR § 97.7 — Control operator"
    };
    static final String[] URLS={
        "https://www.law.cornell.edu/uscode/text/47/301",
        "https://www.law.cornell.edu/cfr/text/47/97.5",
        "https://www.law.cornell.edu/cfr/text/47/97.7"
    };
    static final String CONFIRM="I have an amateur radio license";
    static String guide(){
        return LINKED+"\n\n"+WARNING+" "+RULE+"\n\n"+ADVICE+
            "\n\nThe FCC rules apply to the radio station. Internet audio alone does not establish that a station transmitted. A transmitting amateur station must have an authorized control operator.";
    }
}
