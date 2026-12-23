import { randomUUID } from 'node:crypto';
import path from 'node:path';
import postgres from 'postgres';
import { drizzle, PostgresJsDatabase } from 'drizzle-orm/postgres-js';
import { migrate } from 'drizzle-orm/postgres-js/migrator';
import { eq } from 'drizzle-orm';
import * as amqplib from 'amqplib';
import {
  PostgreSqlContainer,
  StartedPostgreSqlContainer,
} from '@testcontainers/postgresql';
import {
  RabbitMQContainer,
  StartedRabbitMQContainer,
} from '@testcontainers/rabbitmq';
import { RabbitMqConsumerService } from './rabbitmq-consumer.service';
import { TicketEventMessageHandler } from './ticket-event-message-handler';
import { TicketSalesService } from '../ticket-sales/ticket-sales.service';
import { TicketPurchasedEvent } from '../ticket-sales/ticket-purchased.event';
import * as schema from '../db/schema';
import { ticketSales } from '../db/schema';

// The consumer against a real broker and database: what matters here is the broker-side
// setup the handler's unit tests cannot see -- one message at a time (prefetch 1), and bad
// messages actually landing in the dead-letter queue.
describe('RabbitMqConsumerService', () => {
  jest.setTimeout(120_000);

  const EXCHANGE = 'ticket-platform.events';
  const DLQ = 'analytics-service.ticket-events.dlq';

  let pg: StartedPostgreSqlContainer;
  let rabbit: StartedRabbitMQContainer;
  let sql: postgres.Sql;
  let db: PostgresJsDatabase<typeof schema>;
  let consumer: RabbitMqConsumerService;
  let publisher: amqplib.ChannelModel;
  let channel: amqplib.Channel;

  // Sales are recorded slowly, so a consumer taking more than one message at a time would
  // run a ticket's cancel before its purchase has been written.
  class SlowTicketSalesService extends TicketSalesService {
    async recordSale(event: TicketPurchasedEvent): Promise<void> {
      await new Promise((resolve) => setTimeout(resolve, 500));
      await super.recordSale(event);
    }
  }

  beforeAll(async () => {
    [pg, rabbit] = await Promise.all([
      new PostgreSqlContainer('postgres:14-alpine').start(),
      new RabbitMQContainer('rabbitmq:4-management').start(),
    ]);
    sql = postgres(pg.getConnectionUri());
    db = drizzle(sql, { schema });
    await migrate(db, {
      migrationsFolder: path.join(__dirname, '..', '..', 'drizzle'),
    });

    process.env.RABBITMQ_URL = rabbit.getAmqpUrl();
    consumer = new RabbitMqConsumerService(
      new TicketEventMessageHandler(new SlowTicketSalesService(db)),
    );
    consumer.onModuleInit();
    await consumer.ready();

    publisher = await amqplib.connect(rabbit.getAmqpUrl());
    channel = await publisher.createChannel();
  });

  afterAll(async () => {
    await publisher?.close();
    await consumer?.onModuleDestroy();
    await sql?.end();
    await Promise.all([pg?.stop(), rabbit?.stop()]);
  });

  function publish(routingKey: string, body: unknown) {
    channel.publish(
      EXCHANGE,
      routingKey,
      Buffer.from(typeof body === 'string' ? body : JSON.stringify(body)),
      { contentType: 'application/json', persistent: true },
    );
  }

  async function eventually<T>(
    probe: () => Promise<T | undefined>,
    timeoutMs = 15_000,
  ): Promise<T> {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const value = await probe();
      if (value !== undefined) {
        return value;
      }
      if (Date.now() > deadline) {
        throw new Error('condition not met in time');
      }
      await new Promise((resolve) => setTimeout(resolve, 100));
    }
  }

  it("records a ticket's purchase before its cancel, ending with the sale cancelled", async () => {
    const ticketId = randomUUID();
    publish('ticket.purchased', {
      ticketId,
      ticketTypeId: randomUUID(),
      eventId: randomUUID(),
      organizerId: randomUUID(),
      purchaserId: randomUUID(),
      orderId: null,
      price: 2500,
      currency: 'usd',
      purchasedAt: '2026-12-01T10:15:30',
    });
    publish('ticket.cancelled', {
      ticketId,
      ticketTypeId: randomUUID(),
      eventId: randomUUID(),
      organizerId: randomUUID(),
      purchaserId: randomUUID(),
      orderId: null,
      cancelledAt: '2026-12-02T09:00:00',
      cancelReason: 'ATTENDEE_REQUEST',
    });

    const sale = await eventually(async () => {
      const [row] = await db
        .select()
        .from(ticketSales)
        .where(eq(ticketSales.ticketId, ticketId));
      return row?.cancelledAt ? row : undefined;
    });
    expect(sale.cancelledAt).not.toBeNull();
  });

  it('moves a message that is not JSON to the dead-letter queue', async () => {
    publish('ticket.purchased', 'not json');

    const dead = await eventually(async () => {
      const message = await channel.get(DLQ, { noAck: true });
      return message === false ? undefined : message;
    });
    expect(dead.content.toString()).toBe('not json');
    const [death] = dead.properties.headers?.['x-death'] as Array<{
      queue: string;
      reason: string;
      'routing-keys': string[];
    }>;
    expect(death.queue).toBe('analytics-service.ticket-events');
    expect(death.reason).toBe('rejected');
    expect(death['routing-keys']).toEqual(['ticket.purchased']);
  });
});
