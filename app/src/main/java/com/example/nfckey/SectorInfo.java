package com.example.nfckey;

public class SectorInfo {
    public final int sector;
    public boolean unlocked;
    public boolean scanned;
    public byte[] key;
    public String keyType;
    public byte[][] blocks;

    public SectorInfo(int sector) {
        this.sector = sector;
        this.unlocked = false;
        this.scanned = true;
    }
}
