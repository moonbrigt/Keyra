package cn.keyra.community;

/** Deterministic host-only tests. No vehicle or Bluetooth device required. */
public final class DepartureTest {
    static final String BOARD="ABCDEF01";
    static void assertTrue(boolean b){if(!b)throw new AssertionError();}
    static void assertFalse(boolean b){assertTrue(!b);}
    static void assertNull(Object o){assertTrue(o==null);}
    static void assertNotNull(Object o){assertTrue(o!=null);}
    static void assertEquals(int expected,int actual){
        if(expected!=actual)throw new AssertionError("expected "+expected+", got "+actual);
    }
    static String[] sample(String session,String link,String state,boolean weak){
        return new String[]{"KOBS",BOARD,"000000000000",session,state,"-88",link,"0",weak?"1":"0"};
    }
    static DepartureWait hold(boolean renewed){
        return new DepartureWait(BOARD,sample("A","P","FAR",true),0,7,8,9,15,true,renewed,"R110A",null);
    }
    static void openBeforeTicketAndMultipleDoors(){
        for(int i=0;i<5;i++){
            String door=VehicleRead.departureDoor("CCCCC".substring(0,i)+"O"+"CCCCC".substring(i+1));
            assertTrue(DepartureWait.eligible("R110A",door));
            DepartureWait w=hold(false);
            String[] far=sample("A","P","FAR",true);
            for(int j=1;j<=12;j++){
                assertNull(w.observe(far,j*800,door,"R110A"));assertFalse(w.ready);
            }
            assertNull(w.observe(far,10400,"C","R111A"));assertFalse(w.ready);
            assertNull(w.observe(far,11200,door,"R110A"));assertFalse(w.ready);
            assertNull(w.observe(far,12000,"C","R111A"));assertFalse(w.ready);
            assertNull(w.observe(far,12800,"C","R111A"));assertTrue(w.ready);
        }
    }
    static void refusesUnknownAndNonParked(){
        for(String report:new String[]{"U011A","U101A","X110A","L110A","M111A","X000X","bad",null}){
            assertFalse(DepartureWait.eligible(report,"O"));
            assertNotNull(hold(false).observe(sample("A","P","FAR",true),800,"O",report));
        }
        assertFalse(DepartureWait.eligible("R110A","X"));
        assertNotNull(hold(false).observe(sample("A","P","FAR",true),800,"X","R110A"));
        assertNotNull(hold(false).observe(sample("A","P","FAR",true),800,"C","R111D"));
        assertNotNull(hold(false).observe(sample("A","P","FAR",true),800,"C","L111A"));
    }
    static void ownershipPressTimeoutAndReturn(){
        assertNotNull(hold(false).invalid(BOARD,60001,7,8,9,15,true));
        assertNotNull(hold(false).invalid(BOARD,2301,7,8,9,15,true));
        assertNotNull(hold(false).invalid(BOARD,200,6,8,9,15,true));
        assertNotNull(hold(false).invalid(BOARD,200,7,9,9,15,true));
        assertNotNull(hold(false).invalid(BOARD,200,7,8,10,15,true));
        assertNotNull(hold(false).invalid(BOARD,200,7,8,9,3,true));
        assertNotNull(hold(false).invalid(BOARD,200,7,8,9,15,false));
        assertNotNull(hold(false).invalid("ABCDEF02",200,7,8,9,15,true));
        for(String state:new String[]{"NEAR","NO_SIGNAL","NO_KEY","BUSY","NO_PHONE"})
            assertNotNull(hold(true).observe(sample("B","P",state,false),750,"C","R111A"));
        assertNotNull(hold(true).observe(sample("B","Q","MID",true),750,"C","R111A"));
        assertNotNull(hold(false).observe(sample("B","P","FAR",true),750,"C","R111A"));
        DepartureWait w=hold(true);
        assertNull(w.observe(sample("B","P","MID",true),750,"C","R111A"));
        assertNotNull(w.observe(sample("C","P","MID",true),1500,"C","R111A"));
    }
    static void weakMustBeFreshAndRepeated(){
        DepartureWait w=hold(true);
        String[] mid=sample("B","P","MID",true);
        mid[7]="351";
        assertNull(w.observe(mid,750,"C","R111A"));assertFalse(w.ready);
        mid[7]="0";
        assertNull(w.observe(mid,1500,"C","R111A"));assertFalse(w.ready);
        mid[8]="0";
        assertNull(w.observe(mid,2250,"C","R111A"));assertFalse(w.ready);
        mid[8]="1";
        assertNull(w.observe(mid,3000,"C","R111A"));assertFalse(w.ready);
        assertNull(w.observe(mid,3750,"C","R111A"));assertTrue(w.ready);
    }
    static void autonomousUnlockRearmsOnlyForNewPhysicalVisitAndFreshDeparture(){
        for(int i=0;i<5;i++)for(boolean quiet:new boolean[]{true,false}){
            String door=VehicleRead.departureDoor("CCCCC".substring(0,i)+"O"+"CCCCC".substring(i+1));
            Proximity.Window w=new Proximity.Window();
            String[] far=sample("A","P","FAR",true),mid=sample("A","P","MID",false);
            assertEquals(2,w.solo(far,"C",0,6,false));
            assertEquals(0,w.solo(far,"C",500,6,false));
            assertEquals(0,w.solo(mid,door,1000,6,quiet));
            assertEquals(0,w.solo(far,"C",1300,6,quiet));
            assertEquals(0,w.solo(far,"C",1700,6,quiet));
            assertEquals(2,w.solo(far,"C",2200,6,quiet));
            assertTrue(w.exit);assertEquals(0,w.solo(far,"C",2800,6,false));
        }
    }
    static void autonomousVisitDoesNotCarryOverToAnotherPhoneOrPastUnknownDoor(){
        for(String cause:new String[]{"owner","stream","door"}){
            Proximity.Window w=new Proximity.Window();w.farUsed=true;
            String[] far=sample("A","P","FAR",true);
            w.solo(far,"C",0,6,true);w.solo(far,"O",500,6,true);
            if(cause.equals("owner"))far[6]="B";
            if(cause.equals("stream"))far[3]="B";
            if(cause.equals("door"))w.solo(far,"X",800,6,true);
            for(int t=1200;t<=4000;t+=600)assertEquals(0,w.solo(far,"C",t,6,true));
            assertFalse(w.exit);
        }
    }
    public static void main(String[] args){
        openBeforeTicketAndMultipleDoors();
        refusesUnknownAndNonParked();
        ownershipPressTimeoutAndReturn();
        weakMustBeFreshAndRepeated();
        autonomousUnlockRearmsOnlyForNewPhysicalVisitAndFreshDeparture();
        autonomousVisitDoesNotCarryOverToAnotherPhoneOrPastUnknownDoor();
        System.out.println("Departure tests passed (6)");
    }
}
