package com.example.nfckey;

public class SectorInfo {
    public final int sector;
    public boolean unlocked;
    public byte[] key;
    public String keyType;
    public byte[][] blocks;

    public SectorInfo(int sector) {
        this.sector = sector;
        this.unlocked = false;
    }
}
