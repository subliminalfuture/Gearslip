/* SPDX-License-Identifier: GPL-3.0-only */
package app.gearslip.carplay;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded HID absolute-touch parser. Selects one complete contact, never mixes fingers. */
final class HidTouchDecoder {
    private static final class Globals {
        int page, size, count, report;
        long min, max;
        Globals copy() { Globals g = new Globals(); g.page=page; g.size=size; g.count=count; g.report=report; g.min=min; g.max=max; return g; }
    }
    private static final class Field {
        final int offset, bits; final long min, max;
        Field(int offset, Globals g) { this.offset=offset; bits=g.size; min=g.min; max=g.max; }
        Long read(byte[] data, int prefix) {
            if ((long) offset + bits > (long) (data.length-prefix)*8) return null;
            long value=0;
            for(int n=0;n<bits;n++) if ((data[prefix+(offset+n)/8] & (1<<((offset+n)&7)))!=0) value|=1L<<n;
            if(min<0 && (value & (1L<<(bits-1)))!=0) value|=-1L<<bits;
            return value;
        }
        float normalized(long value) { return Math.max(0f, Math.min(1f,(float)((double)(value-min)/(max-min)))); }
    }
    private static final class Contact {
        final int report; Field tip,button,x,y;
        Contact(int report) { this.report=report; }
        boolean complete() { if(tip==null)tip=button; return tip!=null && x!=null && y!=null && x.max>x.min && y.max>y.min; }
    }
    private final Contact contact;
    private HidTouchDecoder(Contact contact) { this.contact=contact; }

    static HidTouchDecoder parse(byte[] descriptor) {
        if(descriptor==null || descriptor.length==0 || descriptor.length>4096) return null;
        Globals g=new Globals(); ArrayDeque<Globals> stack=new ArrayDeque<>();
        ArrayDeque<Integer> collections=new ArrayDeque<>(); collections.push(0);
        int nextCollection=0; List<Integer> usages=new ArrayList<>(); Integer usageMin=null,usageMax=null;
        Map<Integer,Integer> offsets=new HashMap<>(); Map<String,Contact> contacts=new LinkedHashMap<>();
        for(int at=0;at<descriptor.length;) {
            int token=descriptor[at++]&255;
            if(token==0xfe) return null;
            int bytes=(token&3)==3?4:token&3;
            if(at>descriptor.length-bytes) return null;
            long value=0; for(int n=0;n<bytes;n++) value|=(descriptor[at+n]&255L)<<(8*n);
            long signed=bytes==1?(byte)value:bytes==2?(short)value:bytes==4?(int)value:0;
            at+=bytes; int type=(token>>2)&3,tag=token>>4;
            if(type==1) {
                switch(tag) {
                    case 0: if(value>65535) return null; g.page=(int)value; break;
                    case 1: g.min=signed; break;
                    case 2: g.max=g.min<0?signed:value; break;
                    case 7: g.size=(int)value; break;
                    case 8: if(value<1 || value>255) return null; g.report=(int)value; break;
                    case 9: g.count=(int)value; break;
                    case 10: if(stack.size()>=16) return null; stack.push(g.copy()); break;
                    case 11: if(stack.isEmpty()) return null; g=stack.pop(); break;
                    default: break;
                }
            } else if(type==2) {
                int usage=bytes==4?(int)value:(g.page<<16)|(int)value;
                if(tag==0) { if(usages.size()>=256) return null; usages.add(usage); }
                else if(tag==1) usageMin=usage;
                else if(tag==2) usageMax=usage;
            } else if(type==0) {
                if(tag==10) { // A logical Finger collection owns its own contact fields.
                    if(collections.size()>=32) return null;
                    int usage=usages.isEmpty()?0:usages.get(0);
                    collections.push(usage==0x000d0022?++nextCollection:collections.peek());
                } else if(tag==12) {
                    if(collections.size()<=1) return null; collections.pop();
                } else if(tag==8) {
                    if(g.size<1 || g.size>32 || g.count<1 || g.count>256) return null;
                    int offset=offsets.containsKey(g.report)?offsets.get(g.report):0;
                    if((long)offset+(long)g.size*g.count>32768) return null;
                    if(usageMin!=null && usageMax!=null) {
                        if(usageMax<usageMin || (long)usageMax-usageMin>255) return null;
                        for(int n=0;n<=(long)usageMax-usageMin;n++) usages.add(usageMin+n);
                    }
                    if((value&3)==2) {
                        String key=g.report+":"+collections.peek();
                        Contact c=contacts.get(key);
                        if(c==null) { if(contacts.size()>=64) return null; c=new Contact(g.report);contacts.put(key,c); }
                        for(int n=0;n<g.count && n<usages.size();n++) {
                            int usage=usages.get(n); Field f=new Field(offset+n*g.size,g);
                            if(usage==0x000d0042 && c.tip==null) c.tip=f;
                            if(usage==0x00090001 && c.button==null) c.button=f;
                            if((value&4)==0 && usage==0x00010030 && c.x==null) c.x=f;
                            if((value&4)==0 && usage==0x00010031 && c.y==null) c.y=f;
                        }
                    }
                    offsets.put(g.report,offset+g.size*g.count);
                }
                usages.clear();usageMin=null;usageMax=null;
            }
        }
        if(collections.size()!=1 || !stack.isEmpty()) return null;
        for(Contact c:contacts.values()) if(c.complete()) return new HidTouchDecoder(c);
        return null;
    }
    float[] decode(byte[] data) {
        if(data==null || data.length>4096) return null;
        int prefix=contact.report==0?0:1;
        if(prefix==1 && (data.length==0 || (data[0]&255)!=contact.report)) return null;
        Long tip=contact.tip.read(data,prefix),x=contact.x.read(data,prefix),y=contact.y.read(data,prefix);
        if(tip==null || x==null || y==null) return null;
        return new float[]{tip==0?0:1,contact.x.normalized(x),contact.y.normalized(y)};
    }
}
