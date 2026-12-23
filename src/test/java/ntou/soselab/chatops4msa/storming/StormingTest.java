package ntou.soselab.chatops4msa.storming;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The EventStorming bot, step by step, with Discord, Miro and the LLM faked: no network, no API key, no Spring.
 * Each harness prints what people would see. Run all of it: mvn test -Dtest=StormingTest
 */
class StormingTest {

    @Test
    @DisplayName("按鈕、表單、選單按下去之後原訊息怎麼變")
    void ack() throws Exception {
        Bench.run(AckHarness::run);
    }

    @Test
    @DisplayName("AI 在忙一場的時候，其他場和 Discord 都不用等")
    void busy() throws Exception {
        Bench.run(BusyHarness::run);
    }

    @Test
    @DisplayName("bot 排好的時間軸畫成流程圖")
    void arrangedFlow() throws Exception {
        Bench.run(ArrangedFlowHarness::run);
    }

    @Test
    @DisplayName("Aggregate 設計畫布")
    void canvas() throws Exception {
        Bench.run(CanvasHarness::run);
    }

    @Test
    @DisplayName("Aggregate 修改和劃邊界")
    void design() throws Exception {
        Bench.run(DesignHarness::run);
    }

    @Test
    @DisplayName("私訊 bot")
    void dm() throws Exception {
        Bench.run(DmHarness::run);
    }

    @Test
    @DisplayName("流程圖")
    void flowChart() throws Exception {
        Bench.run(FlowChartHarness::run);
    }

    @Test
    @DisplayName("Big Picture 版本接到 Process Modelling")
    void flow() throws Exception {
        Bench.run(FlowHarness::run);
    }

    @Test
    @DisplayName("按鈕 id 和討論串裡的指令限制")
    void guard() throws Exception {
        Bench.run(GuardHarness::run);
    }

    @Test
    @DisplayName("每一步的說明")
    void intro() throws Exception {
        Bench.run(IntroHarness::run);
    }

    @Test
    @DisplayName("加人、角色、對應 Miro 帳號")
    void join() throws Exception {
        Bench.run(JoinHarness::run);
    }

    @Test
    @DisplayName("整理並排時間軸")
    void merge() throws Exception {
        Bench.run(MergeHarness::run);
    }

    @Test
    @DisplayName("人員與外部系統、範圍卡")
    void people() throws Exception {
        Bench.run(PeopleHarness::run);
    }

    @Test
    @DisplayName("私下問便利貼作者")
    void privateAsk() throws Exception {
        Bench.run(PrivateAskHarness::run);
    }

    @Test
    @DisplayName("清除紀錄")
    void reset() throws Exception {
        Bench.run(ResetHarness::run);
    }

    @Test
    @DisplayName("參與角色和泳道")
    void roles() throws Exception {
        Bench.run(RolesHarness::run);
    }

    @Test
    @DisplayName("開場和指令定義")
    void start() throws Exception {
        Bench.run(StartHarness::run);
    }

    @Test
    @DisplayName("切時間軸")
    void timelineFlow() throws Exception {
        Bench.run(TimelineFlowHarness::run);
    }
}
