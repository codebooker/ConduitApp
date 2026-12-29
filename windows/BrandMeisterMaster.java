package local.relay.voice;

// Offline snapshot of https://api.brandmeister.network/v2/master
record BrandMeisterMaster(String country,String id) {
    static final BrandMeisterMaster CUSTOM=new BrandMeisterMaster("Custom hostname","");
    static final BrandMeisterMaster[] options={
        new BrandMeisterMaster("Australia","5051"),
        new BrandMeisterMaster("Austria","2322"),
        new BrandMeisterMaster("Belgium","2061"),
        new BrandMeisterMaster("Brazil","7242"),
        new BrandMeisterMaster("Bulgaria","2841"),
        new BrandMeisterMaster("Canada","3021"),
        new BrandMeisterMaster("Chile","7301"),
        new BrandMeisterMaster("China","4602"),
        new BrandMeisterMaster("Czechia","2302"),
        new BrandMeisterMaster("Denmark","2382"),
        new BrandMeisterMaster("Finland","2441"),
        new BrandMeisterMaster("France","2081"),
        new BrandMeisterMaster("France","2082"),
        new BrandMeisterMaster("Germany","2621"),
        new BrandMeisterMaster("Germany","2622"),
        new BrandMeisterMaster("Greece","2022"),
        new BrandMeisterMaster("Hungary","2162"),
        new BrandMeisterMaster("Ireland","2721"),
        new BrandMeisterMaster("Israel","4251"),
        new BrandMeisterMaster("Italy","2222"),
        new BrandMeisterMaster("Malaysia","5021"),
        new BrandMeisterMaster("Mexico","3341"),
        new BrandMeisterMaster("Netherlands","2041"),
        new BrandMeisterMaster("Norway","2421"),
        new BrandMeisterMaster("Philippines","5151"),
        new BrandMeisterMaster("Poland","2602"),
        new BrandMeisterMaster("Portugal","2682"),
        new BrandMeisterMaster("Romania","2262"),
        new BrandMeisterMaster("Russia","2502"),
        new BrandMeisterMaster("Russia","2503"),
        new BrandMeisterMaster("Slovenia","2931"),
        new BrandMeisterMaster("South Africa","6551"),
        new BrandMeisterMaster("South Korea","4501"),
        new BrandMeisterMaster("Spain","2141"),
        new BrandMeisterMaster("Sweden","2402"),
        new BrandMeisterMaster("Switzerland","2282"),
        new BrandMeisterMaster("United Kingdom","2341"),
        new BrandMeisterMaster("United States","3102"),
        new BrandMeisterMaster("United States","3103"),
        new BrandMeisterMaster("United States","3104"),
        CUSTOM
    };
    String host(){return this==CUSTOM?"":id+".master.brandmeister.network";}
    public String toString(){return this==CUSTOM?country:country+" · "+id;}
    static BrandMeisterMaster find(String host){
        for(var option:options)if(option.host().equalsIgnoreCase(host.trim()))return option;
        return CUSTOM;
    }
}
