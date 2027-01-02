package dev.filmroom
import dev.filmroom.engine.NativeMemoryPolicy as P
import dev.filmroom.engine.NativeMemorySnapshot
import dev.filmroom.diagnostics.SafeInfo
import org.junit.Assert.*
import org.junit.Test
class NativeMemoryPolicyTest {
 @Test fun stagedZoomRoundsDownAcrossEveryStepWithoutChangingLegacyOrRamThresholds(){
  fun memory(headroom:Long,total:Long=8192)=NativeMemorySnapshot(headroom+256*P.MIB,256*P.MIB,false,total*P.MIB)
  fun staged(snapshot:NativeMemorySnapshot)=P.chooseZoomBudgetMiB(snapshot,staged=true)
  for(step in 640..768 step 16) {
   val at=memory(4L*step*P.MIB,5120)
   val below=at.copy(availableBytes=at.availableBytes-1)
   assertEquals(step,staged(at))
   assertEquals(if(step==640)512 else step-16,staged(below))
   assertEquals(512,P.chooseZoomBudgetMiB(below))
   assertEquals(512,staged(at.copy(lowRamDevice=true)))
   assertEquals(512,staged(at.copy(totalBytes=5119*P.MIB)))
   assertEquals(512,staged(at.copy(totalBytes=at.availableBytes-1)))
   assertNull(staged(at.copy(lowMemory=true)))
   assertNull(staged(at.copy(thresholdBytes=-1)))
  }
  assertEquals(736,staged(memory(2992*P.MIB)))
  assertEquals(752,staged(memory(3032*P.MIB)))
  assertEquals(768,staged(memory(3156*P.MIB)))
  assertEquals(768,staged(memory(4096*P.MIB-1)))
  assertEquals(768,staged(memory(4096*P.MIB,7167)))
  assertEquals(1024,staged(memory(4096*P.MIB,7168)))
  assertEquals(416,staged(memory(1664*P.MIB)))
 }
 @Test fun compactTierRequiresNegotiationAndKeepsFourfoldHeadroom(){
  val memory=NativeMemorySnapshot((2539+256)*P.MIB,256*P.MIB,false,8192*P.MIB)
  assertEquals(512,P.chooseZoomBudgetMiB(memory,staged=true))
  assertEquals(512,P.chooseZoomBudgetMiB(memory,compact=true))
  assertEquals(624,P.chooseZoomBudgetMiB(memory,staged=true,compact=true))
  assertEquals(512,P.chooseZoomBudgetMiB(memory.copy(availableBytes=(2496+256)*P.MIB-1),true,true))
  assertEquals(624,P.chooseZoomBudgetMiB(memory.copy(availableBytes=(2496+256)*P.MIB),true,true))
  assertEquals(640,P.chooseZoomBudgetMiB(memory.copy(availableBytes=(2560+256)*P.MIB),true,true))
  assertEquals(512,P.chooseZoomBudgetMiB(memory.copy(lowRamDevice=true),true,true))
  assertNull(P.chooseZoomBudgetMiB(memory.copy(lowMemory=true),true,true))
 }
 @Test fun zoomRequiresDeviceCapacityAndFourfoldAvailableHeadroom(){
  fun memory(extra:Long,ram:Long=8192)=NativeMemorySnapshot((extra+256)*P.MIB,256*P.MIB,false,ram*P.MIB)
  assertEquals(512,P.chooseZoomBudgetMiB(memory(3071)))
  assertEquals(512,P.chooseZoomBudgetMiB(memory(4096,5119)))
  assertEquals(768,P.chooseZoomBudgetMiB(memory(3072,5120)))
  assertEquals(768,P.chooseZoomBudgetMiB(memory(4096,7167)))
  assertEquals(768,P.chooseZoomBudgetMiB(memory(4095)))
  assertEquals(1024,P.chooseZoomBudgetMiB(memory(4096,7168)))
  assertEquals(1024,P.chooseZoomBudgetMiB(memory(7500)))
  val ample=memory(4096)
  assertEquals(512,P.chooseBudgetMiB(ample.availableBytes,ample.thresholdBytes,false))
  assertEquals(512,P.chooseZoomBudgetMiB(ample.copy(lowRamDevice=true)))
  assertEquals(512,P.chooseZoomBudgetMiB(ample.copy(totalBytes=0)))
  assertEquals(512,P.chooseZoomBudgetMiB(memory(7500,7168)))
  assertEquals(416,P.chooseZoomBudgetMiB(memory(1664)))
  assertNull(P.chooseZoomBudgetMiB(memory(511)))
  assertNull(P.chooseZoomBudgetMiB(ample.copy(lowMemory=true)))
  assertNull(P.chooseZoomBudgetMiB(ample.copy(thresholdBytes=-1)))
 }
 @Test fun largerEnvelopesOnlyApplyToMaximumZoomAndSurviveDiagnostics(){
  assertFalse(P.zoomFrameFloorFits(3072,3072,768))
  assertTrue(P.zoomFrameFloorFits(3072,3072,1024))
  for(budget in (624..768 step 16).toList()+1024){
   assertTrue(P.validRefinementBudget(budget,3072))
   assertFalse(P.validRefinementBudget(budget,2048))
   assertFalse(P.validRefinementBudget(budget,1536))
   assertThrows(IllegalArgumentException::class.java){P.previewEdge(budget,true)}
   assertThrows(IllegalArgumentException::class.java){P.previewFitsBudget(512,512,budget)}
   assertEquals(budget,SafeInfo.parse(SafeInfo(memoryBudgetMiB=budget).fields()).memoryBudgetMiB)
   assertTrue(P.zoomFrameFloorFits(3072,2304,budget))
   assertTrue(P.zoomFrameFloorFits(2048,3072,budget))
  }
  for(budget in listOf(127,513,608,623,625,639,641,735,767,769,784,1008,1023,1025)){
   assertFalse(P.validRefinementBudget(budget,3072))
   assertFalse(SafeInfo(memoryBudgetMiB=budget).fields().containsKey("memoryBudgetMiB"))
  }
 }
 @Test fun refusesLowOrInsufficientMemoryRatherThanClampingUp(){assertNull(P.chooseBudgetMiB(4096*P.MIB,256*P.MIB,true));assertNull(P.chooseBudgetMiB(767*P.MIB,256*P.MIB,false));assertNull(P.chooseBudgetMiB(128*P.MIB,256*P.MIB,false))}
 @Test fun budgetBoundaryAndCeiling(){assertEquals(128,P.chooseBudgetMiB(768*P.MIB,256*P.MIB,false));assertEquals(512,P.chooseBudgetMiB(8192*P.MIB,256*P.MIB,false));assertEquals(512,P.previewEdge(128));assertEquals(512,P.previewEdge(223));assertEquals(512,P.previewEdge(224))}
 @Test fun detailIsConditionalAndInteractiveRemainsSmall(){
  assertEquals(512,P.previewEdge(512));assertEquals(512,P.previewEdge(415,true))
  assertEquals(768,P.previewEdge(416,true));assertEquals(768,P.previewEdge(512,true))
  assertEquals(512,P.previewEdge(128,true))
  for(budget in 128..512){
   assertEquals(512,P.previewEdge(budget))
   assertTrue(P.previewEdge(budget,true) in setOf(512,768))
  }
 }
 @Test fun settledTierChargesTheOrientedFrameAndRetainsSafety(){
  for((w,h) in listOf(576 to 768,768 to 576)){
   assertEquals(512,P.previewEdge(396,false,w,h))
   assertEquals(768,P.previewEdge(396,true,w,h))
   // 96 MiB + 540 B/pixel + 16 MiB safety = 339.8125 MiB.
   assertEquals(512,P.previewEdge(339,true,w,h))
   assertEquals(768,P.previewEdge(340,true,w,h))
   assertEquals(768,P.previewEdge(416,true,w,h))
  }
  assertEquals(512,P.previewEdge(396,true,768,768))
  assertEquals(768,P.previewEdge(416,true,768,768))
  assertFalse(P.detailFits(768,768,396))
 }
 @Test fun baselineAdmissionUsesActualSizeAndNeverInflatesBudget(){
  assertFalse(P.previewFitsBudget(512,512,128))
  assertFalse(P.previewFitsBudget(512,512,223))
  assertTrue(P.previewFitsBudget(512,512,224))
  assertFalse(P.previewFitsBudget(512,384,191))
  assertTrue(P.previewFitsBudget(512,384,192))
  assertFalse(P.previewFitsBudget(384,512,191))
  assertTrue(P.previewFitsBudget(384,512,192))
  assertTrue(P.previewFitsBudget(512,128,128))
  assertFalse(P.previewFitsBudget(512,129,128))
  assertTrue(P.previewFitsBudget(128,128,128))
  assertTrue(P.previewFitsBudget(768,768,416))
  assertFalse(P.previewFitsBudget(768,768,383))
  for(budget in 128..512){
   val expected=96*P.MIB+512L*512*512<=budget*P.MIB
   assertEquals(expected,P.previewFitsBudget(512,512,budget))
  }
 }
 @Test fun admissionRejectsInvalidDimensionsAndBudget(){
  for((width,height) in listOf(0 to 512,512 to 0,769 to 512,512 to 769)){
   assertThrows(IllegalArgumentException::class.java){P.previewFitsBudget(width,height,512)}
  }
  for(budget in listOf(127,513))assertThrows(IllegalArgumentException::class.java){P.previewFitsBudget(512,512,budget)}
 }
 @Test fun refinedGatePreservesExistingSettledBudgetAndKeepsItsOwnLimit(){
  assertEquals(416,P.REFINED_MIN_BUDGET_MIB);assertEquals(1536,P.REFINED_PREVIEW_EDGE)
  assertEquals(512,P.previewEdge(P.REFINED_MIN_BUDGET_MIB-1,true))
  assertEquals(768,P.previewEdge(P.REFINED_MIN_BUDGET_MIB,true))
 }
 @Test fun highDetailAdmissionCountsDirectBuffersAndStaysBounded(){
  assertEquals(96*P.MIB+768L*768*540,dev.filmroom.engine.NativeWorkReservations.previewEstimate(768,768))
  assertTrue(dev.filmroom.engine.NativeWorkReservations.previewEstimate(768,768)<416*P.MIB)
  assertThrows(IllegalArgumentException::class.java){dev.filmroom.engine.NativeWorkReservations.previewEstimate(769,768)}
 }
}
